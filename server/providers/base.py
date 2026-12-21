"""Abstract base class for pluggable real-time Live model adapters."""
from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any, Awaitable, Callable, Dict, Optional

from server.protocol import EmitAudioFn, EmitJsonFn, debug_event, error_event, status_event

ToolExecutorFn = Callable[[str, Dict[str, Any]], Awaitable[Dict[str, Any]]]


class LiveProviderAdapter(ABC):
    """Unified interface implemented by every Live model provider."""

    provider_id: str = "base"

    def __init__(
        self,
        config: Dict[str, Any],
        emit_json: EmitJsonFn,
        emit_audio: EmitAudioFn,
        tool_executor: Optional[ToolExecutorFn] = None,
    ) -> None:
        self.config = config
        self.emit_json = emit_json
        self.emit_audio = emit_audio
        self.tool_executor = tool_executor
        self._closed = False

    async def debug(self, direction: str, event: str, summary: str = "") -> None:
        await self.emit_json(debug_event(direction, self.provider_id, event, summary))

    async def set_status(self, state: str, detail: str = "") -> None:
        await self.emit_json(status_event(state, detail))

    async def emit_error(self, code: str, message: str) -> None:
        await self.emit_json(error_event(code, message))

    @abstractmethod
    async def connect(self) -> None:
        """Open upstream WebSocket, authenticate, initialize session, and start reader loop."""

    @abstractmethod
    async def send_audio(self, pcm16_16k: bytes) -> None:
        """Stream a chunk of 16 kHz mono PCM16 S16LE microphone audio."""

    async def send_video_encoded(
        self,
        source: str,
        capture_samples: int,
        flags: int,
        encoded_frame: bytes,
    ) -> None:
        """Stream an encoded video frame (VP8 / H.264 Annex B) for providers supporting native video streams."""
        return None

    async def send_video_jpeg(self, jpeg_bytes: bytes) -> None:
        """Stream a JPEG camera/screen frame (for Gemini Live / Qwen-Omni / snapshot fallback)."""
        return None

    async def send_screen_audio(self, capture_samples: int, pcm16_16k: bytes) -> None:
        """Stream 16kHz mono PCM16 screen/system audio (MOSS-Live tagged-v1 0x07)."""
        return None

    async def send_text(self, text: str) -> None:
        """Send a user text message mid-session."""
        return None

    async def send_image(self, mime_type: str, base64_data: str, prompt: str = "") -> None:
        """Send a single camera snapshot image (+ optional prompt) to the model."""
        return None

    async def set_mic_state(self, enabled: bool) -> None:
        return None

    async def set_video_state(
        self,
        source: str,
        enabled: bool,
        codec: Optional[str] = None,
        mode: str = "stream",
        audio: Optional[bool] = None,
    ) -> None:
        return None

    async def set_video_focus(self, source: str) -> None:
        return None

    async def change_voice(self, voice_id: str) -> None:
        return None

    async def update_session(self, updates: Dict[str, Any]) -> None:
        return None

    async def report_playback_chunk_completed(self, run_id: str, turn_id: str, chunk_id: str) -> None:
        return None

    async def report_playback_completed(self, run_id: str, turn_id: str) -> None:
        return None

    async def report_playback_stopped(
        self,
        run_id: str,
        turn_id: str,
        played_audio_ms: int,
        reason: str = "interrupted",
    ) -> None:
        return None

    async def cancel_response(self) -> None:
        return None

    @abstractmethod
    async def close(self) -> None:
        """Gracefully end the upstream session (collecting usage receipt if supported) and release resources."""
