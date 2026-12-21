"""Alibaba Cloud DashScope Qwen-Omni-Realtime adapter."""
from __future__ import annotations

import asyncio
import base64
import json
import uuid
from typing import Any, Dict, Optional
from urllib.parse import urlencode

import websockets

from server.audio_utils import build_ws_connect_kwargs, create_tls_context, pcm16_duration_ms
from server.phone_controller import get_openai_tools
from server.providers.base import LiveProviderAdapter, ToolExecutorFn
from server.protocol import EmitAudioFn, EmitJsonFn, transcript_event


class QwenOmniAdapter(LiveProviderAdapter):
    provider_id = "qwen_omni"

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
        self._created_event = asyncio.Event()
        self._audio_chunks_sent = 0
        self._current_run_id = "qwen-1"
        self._output_sample_rate = 24000

    async def connect(self) -> None:
        api_key = str(self.config.get("api_key") or "").strip()
        if not api_key:
            raise ValueError("通义千问 DashScope API Key 未配置，请在设置中填写。")

        ws_base = str(self.config.get("ws_url") or "wss://dashscope.aliyuncs.com/api-ws/v1/realtime").strip()
        model = str(self.config.get("model") or "qwen-omni-turbo-realtime").strip()
        sep = "&" if "?" in ws_base else "?"
        url = f"{ws_base}{sep}{urlencode({'model': model})}"

        await self.set_status("connecting", f"正在连接通义千问 ({model})...")
        await self.debug("sys", "ws.connect", url)

        kwargs = build_ws_connect_kwargs(
            headers={"Authorization": f"Bearer {api_key}"},
            ssl_context=create_tls_context(),
        )
        self._ws = await websockets.connect(url, **kwargs)
        self._reader_task = asyncio.create_task(self._read_loop())

        try:
            await asyncio.wait_for(self._created_event.wait(), timeout=10.0)
        except asyncio.TimeoutError:
            pass

        session_cfg: Dict[str, Any] = {
            "modalities": ["text", "audio"],
            "voice": str(self.config.get("voice_id") or "Chelsie"),
            "input_audio_format": "pcm16",
            "output_audio_format": "pcm16",
            "smooth_output": True,
            "turn_detection": {
                "type": "server_vad",
                "threshold": 0.5,
                "silence_duration_ms": 800,
            },
        }
        instructions = str(self.config.get("instructions") or "").strip()
        if instructions:
            session_cfg["instructions"] = instructions
        if self.tool_executor and self.config.get("phone_control_enabled", True):
            session_cfg["tools"] = get_openai_tools()

        await self._ws.send(json.dumps({
            "event_id": f"ev-{uuid.uuid4().hex[:8]}",
            "type": "session.update",
            "session": session_cfg,
        }, ensure_ascii=False))
        await self.debug("out", "session.update", f"model={model} voice={session_cfg['voice']}")

        await self.emit_json({
            "type": "session.ready",
            "provider": self.provider_id,
            "session_id": f"qwen-{uuid.uuid4().hex[:8]}",
            "input_sample_rate": 16000,
            "output_sample_rate": self._output_sample_rate,
            "video_negotiated": {"mode": "jpeg", "fps": 1},
            "capabilities": {
                "video_stream": True,
                "screen_share": True,
                "video_snapshot": True,
                "phone_control": bool(self.tool_executor),
                "playback_ack": False,
                "dynamic_voices": False,
            },
        })
        await self.set_status("ready", "通义千问 Qwen-Omni 已就绪")

    async def _read_loop(self) -> None:
        try:
            async for raw in self._ws:
                if isinstance(raw, (bytes, bytearray)):
                    continue
                ev = json.loads(raw)
                etype = ev.get("type", "")
                if etype != "response.audio.delta":
                    await self.debug("in", etype, raw[:220])

                if etype == "session.created":
                    self._created_event.set()

                elif etype == "input_audio_buffer.speech_started":
                    await self.emit_json({
                        "type": "audio.stop",
                        "run_id": self._current_run_id,
                        "turn_id": self._current_run_id,
                        "reason": "speech_started",
                    })
                    await self.set_status("listening", "正在聆听...")

                elif etype == "input_audio_buffer.speech_stopped":
                    await self.set_status("thinking", "思考中...")

                elif etype == "conversation.item.input_audio_transcription.completed":
                    await self.emit_json(transcript_event(
                        "user",
                        ev.get("transcript", ""),
                        mode="replace",
                        final=True,
                        turn_id=ev.get("item_id"),
                    ))

                elif etype == "response.created":
                    self._current_run_id = (ev.get("response") or {}).get("id") or uuid.uuid4().hex[:8]

                elif etype == "response.audio.delta":
                    delta = ev.get("delta")
                    if delta:
                        pcm = base64.b64decode(delta)
                        await self.set_status("speaking", "Qwen-Omni 正在回复...")
                        await self.emit_audio(
                            pcm,
                            {
                                "type": "audio.meta",
                                "run_id": ev.get("response_id") or self._current_run_id,
                                "turn_id": ev.get("item_id") or self._current_run_id,
                                "chunk_id": uuid.uuid4().hex[:8],
                                "sample_rate": self._output_sample_rate,
                                "duration_ms": round(pcm16_duration_ms(pcm, self._output_sample_rate), 1),
                                "require_ack": False,
                            },
                        )

                elif etype == "response.audio.done":
                    await self.emit_json({
                        "type": "audio.done",
                        "run_id": ev.get("response_id") or self._current_run_id,
                        "turn_id": ev.get("item_id") or self._current_run_id,
                    })

                elif etype in ("response.audio_transcript.delta", "response.text.delta"):
                    if ev.get("delta"):
                        await self.emit_json(transcript_event(
                            "assistant",
                            ev["delta"],
                            mode="delta",
                            final=False,
                            turn_id=ev.get("item_id") or self._current_run_id,
                            run_id=ev.get("response_id") or self._current_run_id,
                        ))

                elif etype in ("response.audio_transcript.done", "response.text.done"):
                    text = ev.get("transcript") or ev.get("text") or ""
                    if text:
                        await self.emit_json(transcript_event(
                            "assistant",
                            text,
                            mode="replace",
                            final=True,
                            turn_id=ev.get("item_id") or self._current_run_id,
                            run_id=ev.get("response_id") or self._current_run_id,
                        ))

                elif etype == "response.function_call_arguments.done" and self.tool_executor:
                    call_id = str(ev.get("call_id") or "")
                    name = str(ev.get("name") or "")
                    raw_args = ev.get("arguments") or "{}"
                    if call_id and name:
                        asyncio.create_task(self._run_tool_call(call_id, name, raw_args))

                elif etype == "response.done":
                    await self.set_status("ready", "对话就绪")

                elif etype == "error":
                    err = ev.get("error") or {}
                    await self.emit_error(str(err.get("code") or "qwen_error"), str(err.get("message") or raw))
        except websockets.ConnectionClosed as exc:
            if not self._closed:
                await self.set_status("closed", f"通义连接断开 ({exc.code})")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            if not self._closed:
                await self.emit_error("qwen_ws_error", str(exc))
        finally:
            self._created_event.set()

    async def _run_tool_call(self, call_id: str, name: str, raw_args: Any) -> None:
        try:
            args = json.loads(raw_args) if isinstance(raw_args, str) else (raw_args or {})
        except Exception:
            args = {}
        try:
            res = await self.tool_executor(name, args)
        except Exception as exc:
            res = {"ok": False, "error": str(exc)}
        if isinstance(res, dict):
            res.pop("screenshot_data_url", None)
        if not self._ws or self._closed:
            return
        await self._ws.send(json.dumps({
            "type": "conversation.item.create",
            "item": {
                "type": "function_call_output",
                "call_id": call_id,
                "output": json.dumps(res, ensure_ascii=False),
            },
        }, ensure_ascii=False))
        await self._ws.send(json.dumps({"type": "response.create"}))

    async def send_audio(self, pcm16_16k: bytes) -> None:
        if not self._ws or self._closed or not pcm16_16k:
            return
        self._audio_chunks_sent += 1
        await self._ws.send(json.dumps({
            "event_id": f"aud-{uuid.uuid4().hex[:8]}",
            "type": "input_audio_buffer.append",
            "audio": base64.b64encode(pcm16_16k).decode("ascii"),
        }))

    async def send_video_jpeg(self, jpeg_bytes: bytes) -> None:
        # DashScope requires at least one audio frame before image buffer alignment
        if not self._ws or self._closed or not jpeg_bytes or self._audio_chunks_sent == 0:
            return
        await self._ws.send(json.dumps({
            "event_id": f"img-{uuid.uuid4().hex[:8]}",
            "type": "input_image_buffer.append",
            "image": base64.b64encode(jpeg_bytes).decode("ascii"),
        }))

    async def send_image(self, mime_type: str, base64_data: str, prompt: str = "") -> None:
        if not self._ws or self._closed or not base64_data:
            return
        raw_b64 = base64_data.split(",", 1)[1] if "," in base64_data else base64_data
        if self._audio_chunks_sent == 0:
            # Send a tiny 20ms silence chunk first to satisfy alignment rule
            await self.send_audio(b"\x00" * 640)
        await self._ws.send(json.dumps({
            "event_id": f"snap-{uuid.uuid4().hex[:8]}",
            "type": "input_image_buffer.append",
            "image": raw_b64,
        }))
        if prompt:
            await self.send_text(prompt)

    async def send_text(self, text: str) -> None:
        if not self._ws or self._closed or not text.strip():
            return
        clean = text.strip()
        await self._ws.send(json.dumps({
            "type": "conversation.item.create",
            "item": {
                "type": "message",
                "role": "user",
                "content": [{"type": "input_text", "text": clean}],
            },
        }, ensure_ascii=False))
        await self._ws.send(json.dumps({"type": "response.create"}))
        await self.emit_json(transcript_event("user", clean, mode="replace", final=True, turn_id=f"u-{uuid.uuid4().hex[:6]}"))

    async def cancel_response(self) -> None:
        if self._ws and not self._closed:
            await self._ws.send(json.dumps({"type": "response.cancel"}))

    async def close(self) -> None:
        self._closed = True
        if self._ws is not None:
            try:
                await self._ws.close()
            except Exception:
                pass
            self._ws = None
        if self._reader_task and not self._reader_task.done():
            self._reader_task.cancel()
