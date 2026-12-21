"""Unified client <-> gateway protocol definitions and binary framing."""
from __future__ import annotations

import struct
import time
from typing import Any, Awaitable, Callable, Dict, Optional

# Client -> Gateway binary frame leading tag bytes
BIN_UP_AUDIO_PCM16 = 0x01      # [0x01][pcm16_16k_mono...]
BIN_UP_VIDEO_ENCODED = 0x02    # [0x02][source:1B (0=cam,1=scr)][capture_samples:u64LE][flags:1B][encoded...]
BIN_UP_VIDEO_JPEG = 0x03       # [0x03][jpeg_bytes...]
BIN_UP_SCREEN_AUDIO = 0x04     # [0x04][capture_samples:u64LE][pcm16_16k_mono...]

# Typed callback aliases
EmitJsonFn = Callable[[Dict[str, Any]], Awaitable[None]]
EmitAudioFn = Callable[[bytes, Dict[str, Any]], Awaitable[None]]


def now_ms() -> int:
    return int(time.time() * 1000)


def parse_encoded_video_frame(payload: bytes):
    """Unpack client binary frame after leading 0x02 tag."""
    if len(payload) < 10:
        raise ValueError("Encoded video frame header too short")
    source_code, capture_samples, flags = struct.unpack("<BQB", payload[:10])
    source = "screen" if source_code == 1 else "camera"
    return source, capture_samples, flags, payload[10:]


def parse_screen_audio_frame(payload: bytes):
    """Unpack client binary frame after leading 0x04 tag."""
    if len(payload) < 8:
        raise ValueError("Screen audio frame header too short")
    (capture_samples,) = struct.unpack("<Q", payload[:8])
    return capture_samples, payload[8:]


def debug_event(direction: str, provider: str, event: str, summary: str) -> Dict[str, Any]:
    return {
        "type": "debug",
        "dir": direction,
        "provider": provider,
        "event": event,
        "summary": summary[:400],
        "ts": now_ms(),
    }


def status_event(state: str, detail: str = "") -> Dict[str, Any]:
    return {
        "type": "status",
        "state": state,
        "detail": detail,
        "ts": now_ms(),
    }


def error_event(code: str, message: str) -> Dict[str, Any]:
    return {
        "type": "error",
        "code": code,
        "message": message,
        "ts": now_ms(),
    }


def transcript_event(
    role: str,
    text: str,
    *,
    mode: str = "replace",
    final: bool = False,
    turn_id: Optional[str] = None,
    run_id: Optional[str] = None,
) -> Dict[str, Any]:
    return {
        "type": "transcript",
        "role": role,
        "mode": mode,
        "text": text,
        "final": final,
        "turn_id": turn_id,
        "run_id": run_id,
        "ts": now_ms(),
    }
