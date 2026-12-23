package com.omnilive.app.core

import com.omnilive.app.model.QuickPreset
import com.omnilive.app.phone.PhoneConfirmRequest
import com.omnilive.app.stage.StageBoardState
import com.omnilive.app.stage.StagePromptRequest

/**
 * Unidirectional Data Flow (UDF) immutable UI state & one-shot effect contract for OmniLive v3.1.0.
 * Zero Android framework references so SessionCoordinator is 100% unit-testable on the JVM.
 */
enum class CallPhase(val wireValue: String) {
    IDLE("idle"),
    CONNECTING("connecting"),
    LIVE("live"),
    CLOSING("closing")
}

enum class VisionSource {
    NONE,
    CAMERA,
    SCREEN
}

data class TranscriptEntry(
    val key: String,
    val role: String, // "user" | "assistant" | "action"
    val text: String,
    val isFinal: Boolean,
    val tsText: String,
    val status: String = "done",
    val detail: String = ""
)

data class OmniCallUiState(
    val providerId: String = "moss_live",
    val providerName: String = "MOSS-Live",
    val modelName: String = "moss-live-1.1",
    val providerAccentHex: Int = 0xFF60A5FA.toInt(),
    val phoneControlEnabled: Boolean = true,
    val callPhase: CallPhase = CallPhase.IDLE,
    val orbState: String = "idle",
    val statusText: String = "轻点极光球，或直接说出指令",
    val subMetaText: String = "Phone Agent 3.0 · 确定性杀后台 · 交互白板 · 精准操控",
    val bannerText: String? = null,
    val micMuted: Boolean = false,
    val audioRouteLabel: String = "扬声器",
    val audioRouteIsBluetooth: Boolean = false,
    val visionSource: VisionSource = VisionSource.NONE,
    val visionLiveStreaming: Boolean = false,
    val visionStatsBadge: String = "",
    val cameraTorchOn: Boolean = false,
    val textComposerVisible: Boolean = false,
    val showingTranscriptStage: Boolean = false,
    val transcripts: List<TranscriptEntry> = emptyList(),
    val stageBoard: StageBoardState = StageBoardState(),
    val activeConfirm: PhoneConfirmRequest? = null,
    val callStartMs: Long = 0L,
    val lastAudioUsageSec: Double = 0.0,
    val lastVideoUsageSec: Double = 0.0,
    val activeAgentRunning: Boolean = false,
    val activeAgentStepCount: Int = 0,
    val activeAgentSummary: String = "",
    val activeAgentStatus: String = ""
) {
    val isIdle: Boolean get() = callPhase == CallPhase.IDLE
    val isLive: Boolean get() = callPhase == CallPhase.LIVE
    val isCameraActive: Boolean get() = visionSource == VisionSource.CAMERA
    val isScreenShareActive: Boolean get() = visionSource == VisionSource.SCREEN
    val showTranscripts: Boolean get() = showingTranscriptStage || isCameraActive
    val showTranscriptTopBar: Boolean get() = showTranscripts && isIdle && transcripts.isNotEmpty()
    val showStageBoardMiniBar: Boolean get() = stageBoard.hasContent() && stageBoard.isVisible && stageBoard.isMinimized
    val showVisionBadge: Boolean get() = isScreenShareActive && visionStatsBadge.isNotBlank()
    val showAgentLiveBar: Boolean get() = isLive && activeAgentSummary.isNotBlank()

    val orbSizeDp: Int
        get() = when {
            isCameraActive -> 80
            showTranscripts -> 100
            else -> 172
        }

    val hudStatusDotHex: Int
        get() = when (orbState) {
            "listening" -> 0xFF34D399.toInt()
            "thinking", "reconnecting", "connecting" -> 0xFFFBBF24.toInt()
            "speaking" -> 0xFF60A5FA.toInt()
            else -> 0xFF2DD4BF.toInt()
        }

    val hudStatusLabel: String
        get() = when (orbState) {
            "listening" -> if (isScreenShareActive) "盯屏聆听" else "聆听中"
            "thinking" -> "思考中"
            "reconnecting" -> "重连中"
            "speaking" -> "回复中"
            else -> if (isScreenShareActive) "盯屏中" else "通话中"
        }

    fun formatCallTelemetry(nowMs: Long): String {
        if (!isLive || callStartMs <= 0L) return subMetaText
        val sec = ((nowMs - callStartMs) / 1000L).toInt().coerceAtLeast(0)
        val mm = (sec / 60).toString().padStart(2, '0')
        val ss = (sec % 60).toString().padStart(2, '0')
        val modeTag = when (visionSource) {
            VisionSource.SCREEN -> "实时屏幕流"
            VisionSource.CAMERA -> "实时镜头流"
            VisionSource.NONE -> "全双工语音"
        }
        return "$mm:$ss · $audioRouteLabel · $modeTag"
    }
}

sealed interface UiEffect {
    data class Toast(val message: String) : UiEffect
    data class ScrollTranscript(val position: Int) : UiEffect
    data class StageBoardRender(val state: StageBoardState, val append: Boolean) : UiEffect
    data object StageBoardClose : UiEffect
    data class ShowStagePrompt(val request: StagePromptRequest, val onSelected: (String?) -> Unit) : UiEffect
    data object DismissStagePrompt : UiEffect
    data class DispatchLivePreset(val preset: QuickPreset) : UiEffect
    data object RequestCallStart : UiEffect
    data object OpenPhoneControl : UiEffect
    data class SyncFloatingHud(val label: String, val dotHex: Int, val micMuted: Boolean) : UiEffect
    data class SendLiveText(val text: String) : UiEffect
    data object TriggerEmergencyStop : UiEffect
}
