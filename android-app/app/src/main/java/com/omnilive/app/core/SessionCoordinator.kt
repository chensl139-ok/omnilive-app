package com.omnilive.app.core

import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.SavedMessage
import com.omnilive.app.model.SavedSession
import com.omnilive.app.phone.PhoneActionRecord
import com.omnilive.app.phone.PhoneConfirmRequest
import com.omnilive.app.stage.StageBoardState
import com.omnilive.app.stage.StagePromptRequest
import com.omnilive.app.stage.VoiceIntentParser
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Pure, JVM-testable Unidirectional Data Flow (UDF) Session Coordinator for OmniLive v3.1.0.
 * Owns all call-lifecycle state, transcript stream, Stage Board state, preset dispatch queue,
 * and hands-free voice safety/decision routing without coupling to Android Views or Activities.
 */
class SessionCoordinator(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onPersistSession: (SavedSession) -> Unit = {}
) {
    private val _state = MutableStateFlow(OmniCallUiState())
    val state: StateFlow<OmniCallUiState> = _state.asStateFlow()

    private val _effects = MutableSharedFlow<UiEffect>(extraBufferCapacity = 64)
    val effects: SharedFlow<UiEffect> = _effects.asSharedFlow()

    private var currentSessionId: String = ""
    private var pendingPreset: QuickPreset? = null

    val current: OmniCallUiState get() = _state.value

    fun syncProvider(providerId: String, model: String, phoneControlEnabled: Boolean) {
        val spec = ProviderCatalog.byId(providerId)
        _state.update {
            it.copy(
                providerId = spec.id,
                providerName = spec.name,
                modelName = model.ifBlank { spec.vendor },
                providerAccentHex = spec.accentHex,
                phoneControlEnabled = phoneControlEnabled
            )
        }
    }

    fun beginConnecting(
        providerId: String,
        model: String,
        phoneControlEnabled: Boolean,
        seedSession: SavedSession? = null
    ) {
        val spec = ProviderCatalog.byId(providerId)
        currentSessionId = UUID.randomUUID().toString().take(12)
        val seededEntries = seedSession?.messages?.map {
            TranscriptEntry(
                key = it.key,
                role = it.role,
                text = it.text,
                isFinal = true,
                tsText = it.tsText,
                status = it.status,
                detail = it.detail
            )
        }.orEmpty()
        _state.update {
            it.copy(
                providerId = spec.id,
                providerName = spec.name,
                modelName = model.ifBlank { spec.vendor },
                providerAccentHex = spec.accentHex,
                phoneControlEnabled = phoneControlEnabled,
                callPhase = CallPhase.CONNECTING,
                orbState = "connecting",
                statusText = if (seedSession != null) "正在延续上次对话 · 连接 ${spec.name}..." else "正在建立 ${spec.name} 实时链路...",
                bannerText = seedSession?.let { s -> "已载入历史上下文 · ${s.previewTitle.take(24)}" },
                micMuted = false,
                visionSource = VisionSource.NONE,
                visionLiveStreaming = false,
                visionStatsBadge = "",
                cameraTorchOn = false,
                textComposerVisible = false,
                showingTranscriptStage = seededEntries.isNotEmpty(),
                transcripts = seededEntries,
                activeConfirm = null,
                callStartMs = 0L,
                lastAudioUsageSec = 0.0,
                lastVideoUsageSec = 0.0,
                activeAgentRunning = false,
                activeAgentStepCount = 0,
                activeAgentSummary = "",
                activeAgentStatus = ""
            )
        }
    }

    /**
     * Marks session live. Returns true if this was a fresh connection (not an auto-reconnect)
     * so the host knows whether to start the native audio engine.
     */
    fun onSessionReady(): Boolean {
        val wasLive = _state.value.callPhase == CallPhase.LIVE
        val startMs = if (wasLive && _state.value.callStartMs > 0L) _state.value.callStartMs else clockMs()
        _state.update {
            it.copy(
                callPhase = CallPhase.LIVE,
                orbState = if (wasLive) it.orbState else "ready",
                callStartMs = startMs
            )
        }
        val queued = pendingPreset
        pendingPreset = null
        if (queued != null) {
            _effects.tryEmit(UiEffect.DispatchLivePreset(queued))
        }
        return !wasLive
    }

    fun onAdapterStatusChanged(rawState: String, detail: String) {
        val normalizedOrb = if (rawState == "reconnecting") "connecting" else rawState
        _state.update {
            it.copy(
                orbState = normalizedOrb,
                statusText = detail.ifBlank { it.statusText },
                bannerText = if (rawState == "reconnecting") "网络波动 · $detail" else it.bannerText
            )
        }
        val snap = _state.value
        _effects.tryEmit(UiEffect.SyncFloatingHud(snap.hudStatusLabel, snap.hudStatusDotHex, snap.micMuted))
    }

    fun beginClosing() {
        if (_state.value.callPhase == CallPhase.IDLE) return
        persistSnapshot()
        _state.update {
            it.copy(
                callPhase = CallPhase.CLOSING,
                orbState = "closing",
                statusText = "正在安全挂断并同步用量回执...",
                visionSource = VisionSource.NONE,
                visionLiveStreaming = false,
                visionStatsBadge = "",
                cameraTorchOn = false,
                activeConfirm = null
            )
        }
    }

    fun finishLocally(detail: String) {
        persistSnapshot()
        pendingPreset = null
        _state.update {
            val keepTranscripts = it.transcripts.isNotEmpty()
            it.copy(
                callPhase = CallPhase.IDLE,
                orbState = "idle",
                callStartMs = 0L,
                micMuted = false,
                visionSource = VisionSource.NONE,
                visionLiveStreaming = false,
                visionStatsBadge = "",
                cameraTorchOn = false,
                textComposerVisible = false,
                activeConfirm = null,
                stageBoard = it.stageBoard.withClosed(),
                showingTranscriptStage = keepTranscripts,
                subMetaText = DEFAULT_SUB_META,
                statusText = detail.ifBlank { DEFAULT_IDLE_STATUS },
                activeAgentRunning = false,
                activeAgentStepCount = 0,
                activeAgentSummary = "",
                activeAgentStatus = ""
            )
        }
    }

    fun onTranscript(role: String, text: String, mode: String, isFinal: Boolean, key: String) {
        if (text.isEmpty() && !isFinal) return
        val ts = formatTime(clockMs())
        var scrollIdx = -1
        _state.update { st ->
            val list = st.transcripts.toMutableList()
            val idx = list.indexOfFirst { it.key == key }
            if (idx >= 0) {
                val cur = list[idx]
                val nextText = if (mode == "delta") cur.text + text else text
                list[idx] = cur.copy(text = nextText, isFinal = isFinal)
                scrollIdx = idx
            } else {
                list.add(TranscriptEntry(key = key, role = role, text = text, isFinal = isFinal, tsText = ts))
                while (list.size > MAX_TRANSCRIPT_ITEMS) list.removeAt(0)
                scrollIdx = list.lastIndex
            }
            st.copy(showingTranscriptStage = true, transcripts = list)
        }
        if (scrollIdx >= 0) _effects.tryEmit(UiEffect.ScrollTranscript(scrollIdx))
    }

    fun onPhoneActionLogged(record: PhoneActionRecord) {
        val statusIcon = when (record.status) {
            "running" -> "⚡"
            "done" -> "✓"
            "denied", "blocked" -> "🛡"
            else -> "!"
        }
        val key = "act:${record.actionId}"
        val ts = formatTime(clockMs())
        var scrollIdx = -1
        _state.update { st ->
            val list = st.transcripts.toMutableList()
            val idx = list.indexOfFirst { it.key == key }
            val entry = TranscriptEntry(
                key = key,
                role = "action",
                text = record.summary,
                isFinal = record.status != "running",
                tsText = ts,
                status = record.status,
                detail = record.detail
            )
            val isNewStep = idx < 0
            if (idx >= 0) {
                list[idx] = entry
                scrollIdx = idx
            } else {
                list.add(entry)
                while (list.size > MAX_TRANSCRIPT_ITEMS) list.removeAt(0)
                scrollIdx = list.lastIndex
            }
            val nextStepCount = if (isNewStep) st.activeAgentStepCount + 1 else st.activeAgentStepCount.coerceAtLeast(1)
            st.copy(
                showingTranscriptStage = true,
                bannerText = "$statusIcon 手机操控 · ${record.summary}",
                transcripts = list,
                activeAgentRunning = record.status == "running",
                activeAgentStepCount = nextStepCount,
                activeAgentSummary = record.summary,
                activeAgentStatus = record.status
            )
        }
        if (scrollIdx >= 0) _effects.tryEmit(UiEffect.ScrollTranscript(scrollIdx))
    }

    fun onUsageReceipt(audioMs: Long, videoMs: Long) {
        val aSec = audioMs / 1000.0
        val vSec = videoMs / 1000.0
        val aFmt = String.format(Locale.US, "%.1f", aSec)
        val vFmt = String.format(Locale.US, "%.1f", vSec)
        _state.update {
            it.copy(
                lastAudioUsageSec = aSec,
                lastVideoUsageSec = vSec,
                bannerText = "本次用量回执 · 语音 ${aFmt}s · 视频 ${vFmt}s（已归档）"
            )
        }
        persistSnapshot()
    }

    fun replaySession(session: SavedSession): Boolean {
        if (_state.value.callPhase != CallPhase.IDLE) {
            _effects.tryEmit(UiEffect.Toast("请先挂断当前通话再回看历史记录"))
            return false
        }
        val entries = session.messages.map {
            TranscriptEntry(
                key = it.key,
                role = it.role,
                text = it.text,
                isFinal = true,
                tsText = it.tsText,
                status = it.status,
                detail = it.detail
            )
        }
        _state.update {
            it.copy(
                transcripts = entries,
                showingTranscriptStage = true,
                bannerText = "历史归档 · ${session.providerName} · ${session.messages.size} 条记录"
            )
        }
        return true
    }

    fun returnToLaunchpad() {
        _state.update {
            it.copy(
                showingTranscriptStage = false,
                bannerText = null,
                activeAgentRunning = false,
                activeAgentSummary = ""
            )
        }
    }

    fun setMicMuted(muted: Boolean) {
        _state.update { it.copy(micMuted = muted) }
        val snap = _state.value
        _effects.tryEmit(UiEffect.SyncFloatingHud(snap.hudStatusLabel, snap.hudStatusDotHex, muted))
    }

    fun setAudioRoute(label: String, isBluetooth: Boolean) {
        _state.update { it.copy(audioRouteLabel = label, audioRouteIsBluetooth = isBluetooth) }
    }

    fun setCameraState(active: Boolean, liveStreaming: Boolean, statsBadge: String = "", torchOn: Boolean = false) {
        _state.update {
            it.copy(
                visionSource = if (active) VisionSource.CAMERA else if (it.visionSource == VisionSource.CAMERA) VisionSource.NONE else it.visionSource,
                visionLiveStreaming = if (active) liveStreaming else if (it.visionSource == VisionSource.CAMERA) false else it.visionLiveStreaming,
                visionStatsBadge = if (active) statsBadge else if (it.visionSource == VisionSource.CAMERA) "" else it.visionStatsBadge,
                cameraTorchOn = if (active) torchOn else false
            )
        }
    }

    fun setCameraTorch(on: Boolean) {
        _state.update { it.copy(cameraTorchOn = on) }
    }

    fun setScreenShareState(active: Boolean, statsBadge: String = "") {
        _state.update {
            it.copy(
                visionSource = if (active) VisionSource.SCREEN else if (it.visionSource == VisionSource.SCREEN) VisionSource.NONE else it.visionSource,
                visionLiveStreaming = if (active) true else if (it.visionSource == VisionSource.SCREEN) false else it.visionLiveStreaming,
                visionStatsBadge = if (active) statsBadge else if (it.visionSource == VisionSource.SCREEN) "" else it.visionStatsBadge
            )
        }
    }

    fun updateVisionBadge(badge: String) {
        _state.update { it.copy(visionStatsBadge = badge) }
    }

    fun toggleTextComposer(): Boolean {
        var next = false
        _state.update {
            next = !it.textComposerVisible
            it.copy(textComposerVisible = next)
        }
        return next
    }

    fun showBanner(text: String?) {
        _state.update { it.copy(bannerText = text) }
    }

    fun showConfirmCard(req: PhoneConfirmRequest) {
        _state.update { it.copy(activeConfirm = req) }
    }

    fun hideConfirmCard() {
        _state.update { it.copy(activeConfirm = null) }
    }

    // Stage Board state machine
    fun onStageBoardShow(title: String, markdown: String, mode: String) {
        val next = _state.value.stageBoard.withShow(title, markdown, mode)
        _state.update { it.copy(stageBoard = next) }
        _effects.tryEmit(UiEffect.StageBoardRender(next, append = false))
    }

    fun onStageBoardUpdate(title: String?, markdown: String, append: Boolean) {
        val next = _state.value.stageBoard.withUpdate(title, markdown, append)
        _state.update { it.copy(stageBoard = next) }
        _effects.tryEmit(UiEffect.StageBoardRender(next, append = append))
    }

    fun onStageBoardMinimized() {
        _state.update { it.copy(stageBoard = it.stageBoard.withMinimized(true)) }
    }

    fun onStageBoardClosed() {
        _state.update { it.copy(stageBoard = it.stageBoard.withClosed()) }
    }

    fun requestStageBoardClose() {
        _state.update { it.copy(stageBoard = it.stageBoard.withClosed()) }
        _effects.tryEmit(UiEffect.StageBoardClose)
    }

    fun onStagePromptRequested(req: StagePromptRequest, onSelected: (String?) -> Unit) {
        _effects.tryEmit(UiEffect.ShowStagePrompt(req, onSelected))
    }

    /**
     * Unified preset execution: triggers immediately when LIVE, or queues and starts call when IDLE.
     */
    fun dispatchPreset(preset: QuickPreset) {
        if (preset.actionType == "phone_sheet") {
            _effects.tryEmit(UiEffect.OpenPhoneControl)
            return
        }
        if (_state.value.callPhase == CallPhase.LIVE) {
            _effects.tryEmit(UiEffect.DispatchLivePreset(preset))
        } else {
            pendingPreset = preset
            _effects.tryEmit(UiEffect.RequestCallStart)
        }
    }

    /**
     * Pure hands-free voice control router:
     * returns a descriptive toast if user speech resolved a confirm dialog, Stage Prompt, or emergency stop.
     */
    fun routeVoiceSafetyLoop(
        userText: String,
        hasPendingConfirm: Boolean,
        tryResolveConfirm: (String) -> Boolean?,
        hasPendingPrompt: Boolean,
        tryResolvePrompt: (String) -> String?,
        isControllingPhone: Boolean
    ): String? {
        if (hasPendingConfirm) {
            val decision = tryResolveConfirm(userText)
            if (decision != null) {
                hideConfirmCard()
                val msg = if (decision) "已口头允许执行" else "已口头拒绝操作"
                _effects.tryEmit(UiEffect.Toast(msg))
                return msg
            }
        }
        if (hasPendingPrompt) {
            val picked = tryResolvePrompt(userText)
            if (picked != null) {
                _effects.tryEmit(UiEffect.DismissStagePrompt)
                val msg = if (picked == "__CANCEL__") "已口头取消决策卡" else "已口头选择：$picked"
                _effects.tryEmit(UiEffect.Toast(msg))
                return msg
            }
        }
        if (isControllingPhone && VoiceIntentParser.parseEmergencyStopIntent(userText)) {
            _effects.tryEmit(UiEffect.TriggerEmergencyStop)
            val msg = "收到口头指令，已立即急停操控"
            _effects.tryEmit(UiEffect.Toast(msg))
            return msg
        }
        return null
    }

    fun exportSavedMessages(): List<SavedMessage> = _state.value.transcripts.map {
        SavedMessage(
            key = it.key,
            role = it.role,
            text = it.text,
            tsText = it.tsText,
            status = it.status,
            detail = it.detail
        )
    }

    fun buildSessionSnapshot(): SavedSession? {
        val st = _state.value
        val msgs = exportSavedMessages()
        if (msgs.isEmpty() || currentSessionId.isBlank()) return null
        val dur = if (st.callStartMs > 0L) ((clockMs() - st.callStartMs) / 1000L).toInt().coerceAtLeast(1) else 0
        return SavedSession(
            id = currentSessionId,
            providerId = st.providerId,
            providerName = st.providerName,
            model = st.modelName,
            startedAtMs = if (st.callStartMs > 0L) st.callStartMs else clockMs(),
            durationSec = dur,
            audioUsageSec = st.lastAudioUsageSec,
            videoUsageSec = st.lastVideoUsageSec,
            messages = msgs
        )
    }

    private fun persistSnapshot() {
        buildSessionSnapshot()?.let(onPersistSession)
    }

    private fun formatTime(ms: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))

    companion object {
        const val MAX_TRANSCRIPT_ITEMS = 120
        const val DEFAULT_IDLE_STATUS = "轻点极光球，或直接说出指令"
        const val DEFAULT_SUB_META = "Phone Agent 4.0 · 长期记忆 · 硬件加密 · 极速直调"
    }
}
