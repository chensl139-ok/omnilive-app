"""OpenAI Realtime API adapter supporting both GA (gpt-realtime) and Beta schemas."""
from __future__ import annotations

import asyncio
import base64
import json
import uuid
from typing import Any, Dict, Optional
from urllib.parse import urlencode

import websockets

from server.audio_utils import (
    build_ws_connect_kwargs,
    create_tls_context,
    pcm16_duration_ms,
    resample_pcm16_mono,
)
from server.phone_controller import get_openai_tools
from server.providers.base import LiveProviderAdapter, ToolExecutorFn
from server.protocol import EmitAudioFn, EmitJsonFn, transcript_event


class OpenAIRealtimeAdapter(LiveProviderAdapter):
    provider_id = "openai_realtime"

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
        self._api_mode = str(config.get("api_mode") or "ga").lower()
        self._provider_rate = int(config.get("sample_rate") or 24000)
        self._current_run_id = "oai-1"
        self._session_id: Optional[str] = None

    def _build_connection_params(self):
        api_key = str(self.config.get("api_key") or "").strip()
        if not api_key:
            raise ValueError(f"{self.provider_id} API Key 未配置，请在设置中填写。")
        ws_base = str(self.config.get("ws_url") or "wss://api.openai.com/v1/realtime").strip()
        model = str(self.config.get("model") or "gpt-realtime").strip()
        auth_mode = str(self.config.get("auth_mode") or "bearer").lower()

        params: Dict[str, str] = {}
        if model:
            params["model"] = model
        headers: Dict[str, str] = {}
        if auth_mode == "api_key_header":
            headers["api-key"] = api_key
        elif auth_mode == "query_key":
            params["api_key"] = api_key
        else:
            headers["Authorization"] = f"Bearer {api_key}"

        if self._api_mode == "beta":
            headers["OpenAI-Beta"] = "realtime=v1"

        sep = "&" if "?" in ws_base else "?"
        url = f"{ws_base}{sep}{urlencode(params)}" if params else ws_base
        return url, headers

    def _build_session_update(self, cfg: Dict[str, Any]) -> Dict[str, Any]:
        voice = str(cfg.get("voice_id") or "marin").strip()
        instructions = str(cfg.get("instructions") or "").strip()

        if self._api_mode == "ga":
            session: Dict[str, Any] = {
                "type": "realtime",
                "output_modalities": ["audio"],
                "audio": {
                    "input": {
                        "format": {"type": "audio/pcm", "rate": self._provider_rate},
                        "turn_detection": {"type": "server_vad", "create_response": True, "interrupt_response": True},
                    },
                    "output": {
                        "format": {"type": "audio/pcm", "rate": self._provider_rate},
                        "voice": voice,
                    },
                },
            }
            if instructions:
                session["instructions"] = instructions
            if self.tool_executor and cfg.get("phone_control_enabled", True):
                session["tools"] = get_openai_tools()
            return {"type": "session.update", "session": session}

        session = {
            "modalities": ["text", "audio"],
            "voice": voice,
            "input_audio_format": "pcm16",
            "output_audio_format": "pcm16",
            "input_audio_transcription": {"model": "whisper-1"},
            "turn_detection": {"type": "server_vad"},
        }
        if instructions:
            session["instructions"] = instructions
        if self.tool_executor and cfg.get("phone_control_enabled", True):
            session["tools"] = get_openai_tools()
        return {"type": "session.update", "session": session}

    async def connect(self) -> None:
        url, headers = self._build_connection_params()
        await self.set_status("connecting", f"正在连接 {self.provider_id} ({self.config.get('model')})...")
        await self.debug("sys", "ws.connect", url.split("api_key=")[0])

        kwargs = build_ws_connect_kwargs(headers=headers, ssl_context=create_tls_context())
        self._ws = await websockets.connect(url, **kwargs)
        self._reader_task = asyncio.create_task(self._read_loop())

        try:
            await asyncio.wait_for(self._created_event.wait(), timeout=10.0)
        except asyncio.TimeoutError:
            await self.debug("sys", "session.created.timeout", "直接发送 session.update")

        update_payload = self._build_session_update(self.config)
        await self._ws.send(json.dumps(update_payload, ensure_ascii=False))
        await self.debug("out", "session.update", f"mode={self._api_mode} voice={self.config.get('voice_id')}")

        await self.emit_json({
            "type": "session.ready",
            "provider": self.provider_id,
            "session_id": self._session_id or f"oai-{uuid.uuid4().hex[:8]}",
            "input_sample_rate": 16000,
            "output_sample_rate": self._provider_rate,
            "video_negotiated": None,
            "capabilities": {
                "video_stream": False,
                "screen_share": False,
                "video_snapshot": True,
                "phone_control": bool(self.tool_executor),
                "playback_ack": False,
                "dynamic_voices": False,
            },
        })
        await self.set_status("ready", "Realtime 会话已就绪")

    async def _read_loop(self) -> None:
        try:
            async for raw in self._ws:
                if isinstance(raw, (bytes, bytearray)):
                    continue
                ev = json.loads(raw)
                etype = ev.get("type", "")

                if etype not in ("response.audio.delta", "response.output_audio.delta"):
                    await self.debug("in", etype, raw[:220])

                if etype == "session.created":
                    self._session_id = (ev.get("session") or {}).get("id")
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
                    rid = (ev.get("response") or {}).get("id") or uuid.uuid4().hex[:8]
                    self._current_run_id = rid

                elif etype in ("response.audio.delta", "response.output_audio.delta"):
                    delta = ev.get("delta")
                    if delta:
                        pcm = base64.b64decode(delta)
                        await self.set_status("speaking", "AI 正在回复...")
                        await self.emit_audio(
                            pcm,
                            {
                                "type": "audio.meta",
                                "run_id": ev.get("response_id") or self._current_run_id,
                                "turn_id": ev.get("item_id") or self._current_run_id,
                                "chunk_id": uuid.uuid4().hex[:8],
                                "sample_rate": self._provider_rate,
                                "duration_ms": round(pcm16_duration_ms(pcm, self._provider_rate), 1),
                                "require_ack": False,
                            },
                        )

                elif etype in ("response.audio.done", "response.output_audio.done"):
                    await self.emit_json({
                        "type": "audio.done",
                        "run_id": ev.get("response_id") or self._current_run_id,
                        "turn_id": ev.get("item_id") or self._current_run_id,
                    })

                elif etype in ("response.audio_transcript.delta", "response.output_audio_transcript.delta", "response.text.delta"):
                    if ev.get("delta"):
                        await self.emit_json(transcript_event(
                            "assistant",
                            ev["delta"],
                            mode="delta",
                            final=False,
                            turn_id=ev.get("item_id") or self._current_run_id,
                            run_id=ev.get("response_id") or self._current_run_id,
                        ))

                elif etype in ("response.audio_transcript.done", "response.output_audio_transcript.done", "response.text.done"):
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
                    await self.emit_error(str(err.get("code") or "realtime_error"), str(err.get("message") or raw))
        except websockets.ConnectionClosed as exc:
            if not self._closed:
                await self.set_status("closed", f"连接断开 ({exc.code})")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            if not self._closed:
                await self.emit_error("openai_ws_error", str(exc))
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
        audio = resample_pcm16_mono(pcm16_16k, 16000, self._provider_rate)
        await self._ws.send(json.dumps({
            "type": "input_audio_buffer.append",
            "audio": base64.b64encode(audio).decode("ascii"),
        }))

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

    async def send_image(self, mime_type: str, base64_data: str, prompt: str = "") -> None:
        if not self._ws or self._closed or not base64_data:
            return
        data_url = base64_data if base64_data.startswith("data:") else f"data:{mime_type};base64,{base64_data}"
        text_prompt = (prompt or "请结合这张图片回答。").strip()
        await self._ws.send(json.dumps({
            "type": "conversation.item.create",
            "item": {
                "type": "message",
                "role": "user",
                "content": [
                    {"type": "input_text", "text": text_prompt},
                    {"type": "input_image", "image_url": data_url},
                ],
            },
        }, ensure_ascii=False))
        await self._ws.send(json.dumps({"type": "response.create"}))
        await self.emit_json(transcript_event("user", f"[图片] {text_prompt}", mode="replace", final=True, turn_id=f"u-{uuid.uuid4().hex[:6]}"))

    async def update_session(self, updates: Dict[str, Any]) -> None:
        if not self._ws or self._closed:
            return
        merged = dict(self.config)
        merged.update(updates)
        await self._ws.send(json.dumps(self._build_session_update(merged), ensure_ascii=False))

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
