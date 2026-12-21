"""ByteDance Volcengine Doubao End-to-End Realtime Dialogue (v3 binary framing) adapter."""
from __future__ import annotations

import asyncio
import gzip
import json
import struct
import uuid
from typing import Any, Dict, Optional, Tuple

import websockets

from server.audio_utils import build_ws_connect_kwargs, create_tls_context, pcm16_duration_ms
from server.providers.base import LiveProviderAdapter, ToolExecutorFn
from server.protocol import EmitAudioFn, EmitJsonFn, transcript_event

# Volcengine v3 Binary Protocol Constants
PROTOCOL_VERSION = 0b0001
DEFAULT_HEADER_SIZE = 0b0001  # 4 bytes

MSG_FULL_CLIENT_REQUEST = 0b0001
MSG_AUDIO_ONLY_REQUEST = 0b0010
MSG_FULL_SERVER_RESPONSE = 0b1001
MSG_AUDIO_ONLY_RESPONSE = 0b1011
MSG_ERROR_INFO = 0b1111

FLAG_WITH_EVENT = 0b0100

SERIAL_RAW = 0b0000
SERIAL_JSON = 0b0001

COMP_NONE = 0b0000
COMP_GZIP = 0b0001

# Client -> Server Event Codes
EV_START_CONNECTION = 1
EV_FINISH_CONNECTION = 2
EV_START_SESSION = 100
EV_FINISH_SESSION = 102
EV_TASK_REQUEST = 200
EV_CHAT_TTS_TEXT = 500
EV_CHAT_TEXT_QUERY = 501

# Server -> Client Event Codes
EV_CONNECTION_STARTED = 50
EV_CONNECTION_FAILED = 51
EV_SESSION_STARTED = 150
EV_SESSION_FINISHED = 152
EV_SESSION_FAILED = 153
EV_TTS_SENTENCE_START = 350
EV_TTS_SENTENCE_END = 351
EV_TTS_RESPONSE = 352
EV_TTS_ENDED = 359
EV_ASR_INFO = 450
EV_ASR_RESPONSE = 451
EV_ASR_ENDED = 459
EV_CHAT_RESPONSE = 550
EV_CHAT_ENDED = 559


def encode_doubao_frame(
    message_type: int,
    event_id: int,
    payload: bytes,
    *,
    session_id: Optional[str] = None,
    serialization: int = SERIAL_JSON,
    compress: bool = True,
) -> bytes:
    """Pack a Volcengine Realtime Dialogue v3 binary frame."""
    comp = COMP_GZIP if compress else COMP_NONE
    body = gzip.compress(payload) if compress else payload
    header = bytes([
        (PROTOCOL_VERSION << 4) | DEFAULT_HEADER_SIZE,
        (message_type << 4) | FLAG_WITH_EVENT,
        (serialization << 4) | comp,
        0x00,
    ])
    parts = [header, struct.pack(">I", event_id)]
    if session_id is not None:
        sid_bytes = session_id.encode("utf-8")
        parts.append(struct.pack(">I", len(sid_bytes)))
        parts.append(sid_bytes)
    parts.append(struct.pack(">I", len(body)))
    parts.append(body)
    return b"".join(parts)


def decode_doubao_frame(data: bytes) -> Dict[str, Any]:
    """Unpack a Volcengine Realtime Dialogue v3 binary frame."""
    if len(data) < 4:
        raise ValueError("Doubao frame too short")
    header_size_bytes = (data[0] & 0x0F) * 4
    msg_type = (data[1] >> 4) & 0x0F
    flags = data[1] & 0x0F
    serialization = (data[2] >> 4) & 0x0F
    compression = data[2] & 0x0F

    offset = header_size_bytes
    result: Dict[str, Any] = {
        "message_type": msg_type,
        "flags": flags,
        "serialization": serialization,
        "compression": compression,
        "event_id": None,
        "session_id": None,
        "error_code": None,
        "payload": b"",
    }

    if msg_type == MSG_ERROR_INFO:
        if len(data) >= offset + 8:
            result["error_code"] = struct.unpack(">I", data[offset:offset + 4])[0]
            offset += 4
            payload_len = struct.unpack(">I", data[offset:offset + 4])[0]
            offset += 4
            raw = data[offset:offset + payload_len]
            if compression == COMP_GZIP and raw:
                raw = gzip.decompress(raw)
            result["payload"] = raw
        return result

    if flags & FLAG_WITH_EVENT:
        if len(data) < offset + 4:
            return result
        event_id = struct.unpack(">I", data[offset:offset + 4])[0]
        result["event_id"] = event_id
        offset += 4
        # Session-scoped events carry a length-prefixed session/connect ID
        if event_id not in (EV_CONNECTION_STARTED, EV_CONNECTION_FAILED):
            if len(data) >= offset + 4:
                sid_len = struct.unpack(">I", data[offset:offset + 4])[0]
                offset += 4
                if sid_len > 0 and len(data) >= offset + sid_len:
                    result["session_id"] = data[offset:offset + sid_len].decode("utf-8", errors="ignore")
                    offset += sid_len

    if len(data) >= offset + 4:
        payload_len = struct.unpack(">I", data[offset:offset + 4])[0]
        offset += 4
        raw = data[offset:offset + payload_len]
        if compression == COMP_GZIP and raw:
            raw = gzip.decompress(raw)
        if serialization == SERIAL_JSON and raw:
            try:
                result["payload"] = json.loads(raw.decode("utf-8"))
            except Exception:
                result["payload"] = raw
        else:
            result["payload"] = raw

    return result


class DoubaoRealtimeAdapter(LiveProviderAdapter):
    provider_id = "doubao_realtime"

    def __init__(
        self,
        config: Dict[str, Any],
        emit_json: EmitJsonFn,
        emit_audio: EmitAudioFn,
        tool_executor: Optional[ToolExecutorFn] = None,
    ) -> None:
        super().__init__(config, emit_json, emit_audio, tool_executor=tool_executor)
        self._ws: Any = None
        self._reader_task: Optional[asyncio.Task] = None
        self._conn_started = asyncio.Event()
        self._sess_started = asyncio.Event()
        self._session_id = str(uuid.uuid4())
        self._output_sample_rate = 24000
        self._current_run_id = "doubao-1"
        self._turn_seq = 0
        self._init_error: Optional[str] = None

    async def connect(self) -> None:
        api_key = str(self.config.get("api_key") or "").strip()
        if not api_key:
            raise ValueError("豆包 Realtime API Key / Access Token 未配置，请在设置中填写。")

        url = str(self.config.get("ws_url") or "wss://openspeech.bytedance.com/api/v3/realtime/dialogue").strip()
        resource_id = str(self.config.get("resource_id") or "volc.speech.dialog").strip()
        app_id = str(self.config.get("app_id") or "").strip()
        app_key = str(self.config.get("app_key") or "PlgvMymc7f3tQnJ6").strip()

        headers: Dict[str, str] = {
            "X-Api-Resource-Id": resource_id,
            "X-Api-App-Key": app_key,
            "X-Api-Connect-Id": str(uuid.uuid4()),
        }
        if app_id:
            headers["X-Api-App-ID"] = app_id
            headers["X-Api-Access-Key"] = api_key
        else:
            headers["X-Api-Key"] = api_key

        await self.set_status("connecting", "正在连接豆包 Realtime...")
        await self.debug("sys", "ws.connect", url)

        kwargs = build_ws_connect_kwargs(headers=headers, ssl_context=create_tls_context())
        self._ws = await websockets.connect(url, **kwargs)
        self._reader_task = asyncio.create_task(self._read_loop())

        # Step 1: StartConnection (event 1)
        await self._ws.send(encode_doubao_frame(MSG_FULL_CLIENT_REQUEST, EV_START_CONNECTION, b"{}"))
        await self.debug("out", "StartConnection", "event=1")
        await asyncio.wait_for(self._conn_started.wait(), timeout=12.0)
        if self._init_error:
            raise RuntimeError(self._init_error)

        # Step 2: StartSession (event 100)
        speaker = str(self.config.get("voice_id") or "zh_female_vv_jupiter_bigtts")
        instructions = str(self.config.get("instructions") or "你是自然热情的中文语音助手。")
        start_payload = {
            "asr": {"extra": {"end_smooth_window_ms": 1500}},
            "tts": {
                "speaker": speaker,
                "audio_config": {
                    "channel": 1,
                    "format": "pcm_s16le",
                    "sample_rate": self._output_sample_rate,
                },
            },
            "dialog": {
                "bot_name": "豆包",
                "system_role": instructions,
                "extra": {"strict_audit": False},
            },
        }
        await self._ws.send(encode_doubao_frame(
            MSG_FULL_CLIENT_REQUEST,
            EV_START_SESSION,
            json.dumps(start_payload, ensure_ascii=False).encode("utf-8"),
            session_id=self._session_id,
        ))
        await self.debug("out", "StartSession", f"speaker={speaker}")
        await asyncio.wait_for(self._sess_started.wait(), timeout=12.0)
        if self._init_error:
            raise RuntimeError(self._init_error)

        await self.emit_json({
            "type": "session.ready",
            "provider": self.provider_id,
            "session_id": self._session_id,
            "input_sample_rate": 16000,
            "output_sample_rate": self._output_sample_rate,
            "video_negotiated": None,
            "capabilities": {
                "video_stream": False,
                "video_snapshot": False,
                "playback_ack": False,
                "dynamic_voices": False,
            },
        })
        await self.set_status("ready", "豆包 Realtime 已就绪")

    async def _read_loop(self) -> None:
        try:
            async for packet in self._ws:
                if not isinstance(packet, (bytes, bytearray)):
                    continue
                frame = decode_doubao_frame(bytes(packet))
                msg_type = frame["message_type"]
                ev_id = frame["event_id"]
                payload = frame["payload"]

                if msg_type == MSG_ERROR_INFO:
                    err_txt = payload.decode("utf-8", errors="ignore") if isinstance(payload, bytes) else str(payload)
                    self._init_error = f"Doubao error {frame['error_code']}: {err_txt}"
                    await self.emit_error(str(frame["error_code"]), err_txt)
                    self._conn_started.set()
                    self._sess_started.set()
                    continue

                if ev_id == EV_CONNECTION_STARTED:
                    await self.debug("in", "ConnectionStarted", "event=50")
                    self._conn_started.set()
                elif ev_id == EV_CONNECTION_FAILED:
                    self._init_error = f"ConnectionFailed: {payload}"
                    self._conn_started.set()
                elif ev_id == EV_SESSION_STARTED:
                    await self.debug("in", "SessionStarted", "event=150")
                    self._sess_started.set()
                elif ev_id == EV_SESSION_FAILED:
                    self._init_error = f"SessionFailed: {payload}"
                    self._sess_started.set()
                elif msg_type == MSG_AUDIO_ONLY_RESPONSE or ev_id == EV_TTS_RESPONSE:
                    if isinstance(payload, (bytes, bytearray)) and payload:
                        pcm = bytes(payload)
                        await self.set_status("speaking", "豆包正在回复...")
                        await self.emit_audio(
                            pcm,
                            {
                                "type": "audio.meta",
                                "run_id": self._current_run_id,
                                "turn_id": self._current_run_id,
                                "chunk_id": uuid.uuid4().hex[:8],
                                "sample_rate": self._output_sample_rate,
                                "duration_ms": round(pcm16_duration_ms(pcm, self._output_sample_rate), 1),
                                "require_ack": False,
                            },
                        )
                elif ev_id == EV_ASR_INFO:
                    await self.debug("in", "ASRInfo", "用户开始说话/打断")
                    await self.emit_json({
                        "type": "audio.stop",
                        "run_id": self._current_run_id,
                        "turn_id": self._current_run_id,
                        "reason": "barge_in",
                    })
                    await self.set_status("listening", "正在聆听...")
                elif ev_id == EV_ASR_RESPONSE and isinstance(payload, dict):
                    results = payload.get("results") or []
                    if results:
                        text = results[0].get("text") or ""
                        is_interim = bool(results[0].get("is_interim"))
                        await self.emit_json(transcript_event(
                            "user",
                            text,
                            mode="replace",
                            final=not is_interim,
                            turn_id=f"u-{self._turn_seq}",
                        ))
                elif ev_id == EV_CHAT_RESPONSE and isinstance(payload, dict):
                    content = payload.get("content") or ""
                    if content:
                        await self.emit_json(transcript_event(
                            "assistant",
                            content,
                            mode="delta",
                            final=False,
                            turn_id=self._current_run_id,
                            run_id=self._current_run_id,
                        ))
                elif ev_id in (EV_TTS_ENDED, EV_CHAT_ENDED):
                    await self.emit_json({
                        "type": "audio.done",
                        "run_id": self._current_run_id,
                        "turn_id": self._current_run_id,
                    })
                    self._turn_seq += 1
                    self._current_run_id = f"doubao-{self._turn_seq}"
                    await self.set_status("ready", "对话就绪")
        except websockets.ConnectionClosed as exc:
            if not self._closed:
                await self.set_status("closed", f"豆包连接断开 ({exc.code})")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            if not self._closed:
                await self.emit_error("doubao_ws_error", str(exc))
        finally:
            self._conn_started.set()
            self._sess_started.set()

    async def send_audio(self, pcm16_16k: bytes) -> None:
        if not self._ws or self._closed or not pcm16_16k:
            return
        frame = encode_doubao_frame(
            MSG_AUDIO_ONLY_REQUEST,
            EV_TASK_REQUEST,
            pcm16_16k,
            session_id=self._session_id,
            serialization=SERIAL_RAW,
            compress=True,
        )
        await self._ws.send(frame)

    async def send_text(self, text: str) -> None:
        if not self._ws or self._closed or not text.strip():
            return
        clean = text.strip()
        frame = encode_doubao_frame(
            MSG_FULL_CLIENT_REQUEST,
            EV_CHAT_TEXT_QUERY,
            json.dumps({"content": clean}, ensure_ascii=False).encode("utf-8"),
            session_id=self._session_id,
        )
        await self._ws.send(frame)
        await self.emit_json(transcript_event("user", clean, mode="replace", final=True, turn_id=f"u-{uuid.uuid4().hex[:6]}"))

    async def close(self) -> None:
        if self._closed:
            return
        try:
            if self._ws is not None:
                await self._ws.send(encode_doubao_frame(
                    MSG_FULL_CLIENT_REQUEST, EV_FINISH_SESSION, b"{}", session_id=self._session_id
                ))
                await self._ws.send(encode_doubao_frame(
                    MSG_FULL_CLIENT_REQUEST, EV_FINISH_CONNECTION, b"{}"
                ))
        except Exception:
            pass
        finally:
            self._closed = True
            if self._ws is not None:
                try:
                    await self._ws.close()
                except Exception:
                    pass
                self._ws = None
            if self._reader_task and not self._reader_task.done():
                self._reader_task.cancel()
