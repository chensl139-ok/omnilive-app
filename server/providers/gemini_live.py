"""Google Gemini Multimodal Live API (BidiGenerateContent) WebSocket adapter."""
from __future__ import annotations

import asyncio
import base64
import json
import uuid
from typing import Any, Dict, Optional
from urllib.parse import urlencode

import websockets

from server.audio_utils import build_ws_connect_kwargs, create_tls_context, pcm16_duration_ms
from server.phone_controller import get_gemini_tools
from server.providers.base import LiveProviderAdapter, ToolExecutorFn
from server.protocol import EmitAudioFn, EmitJsonFn, transcript_event

DEFAULT_GEMINI_WS_URL = (
    "wss://generativelanguage.googleapis.com/ws/"
    "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
)


class GeminiLiveAdapter(LiveProviderAdapter):
    provider_id = "gemini_live"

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
        self._setup_event = asyncio.Event()
        self._turn_seq = 0
        self._current_run_id = "gemini-1"
        self._output_sample_rate = 24000

    async def connect(self) -> None:
        api_key = str(self.config.get("api_key") or "").strip()
        if not api_key:
            raise ValueError("Gemini API Key 未配置，请在设置中填写。")

        base_url = str(self.config.get("ws_url") or DEFAULT_GEMINI_WS_URL).strip()
        sep = "&" if "?" in base_url else "?"
        url = f"{base_url}{sep}{urlencode({'key': api_key})}"

        model = str(self.config.get("model") or "gemini-2.5-flash-native-audio-preview-12-2025").strip()
        if not model.startswith("models/"):
            model = f"models/{model}"

        await self.set_status("connecting", f"正在连接 Gemini Live ({model})...")
        await self.debug("sys", "ws.connect", f"{base_url} model={model}")

        kwargs = build_ws_connect_kwargs(ssl_context=create_tls_context())
        self._ws = await websockets.connect(url, **kwargs)
        self._reader_task = asyncio.create_task(self._read_loop())

        voice_name = str(self.config.get("voice_id") or "Aoede").strip()
        instructions = str(self.config.get("instructions") or "").strip()

        setup_msg: Dict[str, Any] = {
            "setup": {
                "model": model,
                "generationConfig": {
                    "responseModalities": ["AUDIO"],
                    "speechConfig": {
                        "voiceConfig": {
                            "prebuiltVoiceConfig": {"voiceName": voice_name}
                        }
                    },
                },
                "inputAudioTranscription": {},
                "outputAudioTranscription": {},
            }
        }
        if self.tool_executor and self.config.get("phone_control_enabled", True):
            setup_msg["setup"]["tools"] = get_gemini_tools()
        if instructions:
            setup_msg["setup"]["systemInstruction"] = {
                "parts": [{"text": instructions}]
            }

        await self._ws.send(json.dumps(setup_msg, ensure_ascii=False))
        await self.debug("out", "setup", f"model={model} voice={voice_name}")
        await asyncio.wait_for(self._setup_event.wait(), timeout=15.0)

        await self.emit_json({
            "type": "session.ready",
            "provider": self.provider_id,
            "session_id": f"gemini-{uuid.uuid4().hex[:8]}",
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
        await self.set_status("ready", "Gemini Live 已就绪")

    async def _read_loop(self) -> None:
        try:
            async for packet in self._ws:
                raw = packet.decode("utf-8", errors="ignore") if isinstance(packet, (bytes, bytearray)) else packet
                msg = json.loads(raw)
                if "setupComplete" in msg:
                    await self.debug("in", "setupComplete", "Gemini session initialized")
                    self._setup_event.set()
                    continue

                if "toolCall" in msg and self.tool_executor:
                    fcalls = (msg.get("toolCall") or {}).get("functionCalls") or []
                    if fcalls:
                        asyncio.create_task(self._handle_tool_calls(fcalls))
                    continue

                sc = msg.get("serverContent")
                if not isinstance(sc, dict):
                    await self.debug("in", "event", raw[:220])
                    continue

                if sc.get("interrupted"):
                    await self.debug("in", "serverContent.interrupted", "Barge-in")
                    await self.emit_json({
                        "type": "audio.stop",
                        "run_id": self._current_run_id,
                        "turn_id": self._current_run_id,
                        "reason": "interrupted",
                    })
                    await self.set_status("listening", "已打断，继续聆听...")

                in_tx = sc.get("inputTranscription")
                if isinstance(in_tx, dict) and in_tx.get("text"):
                    await self.emit_json(transcript_event(
                        "user",
                        in_tx["text"],
                        mode="delta",
                        final=False,
                        turn_id=f"u-{self._turn_seq}",
                    ))

                out_tx = sc.get("outputTranscription")
                if isinstance(out_tx, dict) and out_tx.get("text"):
                    await self.emit_json(transcript_event(
                        "assistant",
                        out_tx["text"],
                        mode="delta",
                        final=False,
                        turn_id=self._current_run_id,
                        run_id=self._current_run_id,
                    ))

                model_turn = sc.get("modelTurn")
                if isinstance(model_turn, dict):
                    for part in model_turn.get("parts") or []:
                        inline = part.get("inlineData")
                        if isinstance(inline, dict) and inline.get("data"):
                            mime = str(inline.get("mimeType") or "")
                            if mime.startswith("audio/"):
                                pcm = base64.b64decode(inline["data"])
                                await self.set_status("speaking", "Gemini 正在回复...")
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
                        elif part.get("text") and not part.get("thought"):
                            await self.emit_json(transcript_event(
                                "assistant",
                                part["text"],
                                mode="delta",
                                final=False,
                                turn_id=self._current_run_id,
                                run_id=self._current_run_id,
                            ))

                if sc.get("turnComplete"):
                    await self.emit_json({
                        "type": "audio.done",
                        "run_id": self._current_run_id,
                        "turn_id": self._current_run_id,
                    })
                    self._turn_seq += 1
                    self._current_run_id = f"gemini-{self._turn_seq}"
                    await self.set_status("ready", "对话就绪")
        except websockets.ConnectionClosed as exc:
            await self.debug("sys", "ws.closed", f"code={exc.code} reason={exc.reason}")
            if not self._closed:
                await self.set_status("closed", f"Gemini 连接断开 ({exc.code})")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            if not self._closed:
                await self.emit_error("gemini_ws_error", str(exc))
        finally:
            self._setup_event.set()

    async def _handle_tool_calls(self, fcalls) -> None:
        responses = []
        for fc in fcalls:
            cid = fc.get("id") or uuid.uuid4().hex[:8]
            name = fc.get("name") or ""
            args = fc.get("args") if isinstance(fc.get("args"), dict) else {}
            await self.debug("sys", "tool.exec", f"{name}({json.dumps(args, ensure_ascii=False)[:160]})")
            try:
                res = await self.tool_executor(name, args)
            except Exception as exc:
                res = {"ok": False, "error": str(exc)}
            screenshot_url = res.pop("screenshot_data_url", None) if isinstance(res, dict) else None
            if screenshot_url and "," in screenshot_url and self._ws and not self._closed:
                raw_b64 = screenshot_url.split(",", 1)[1]
                await self._ws.send(json.dumps({
                    "realtimeInput": {
                        "mediaChunks": [{"mimeType": "image/png", "data": raw_b64}]
                    }
                }))
            responses.append({"id": cid, "name": name, "response": res})
        if self._ws and not self._closed and responses:
            await self._ws.send(json.dumps({"toolResponse": {"functionResponses": responses}}, ensure_ascii=False))

    async def send_audio(self, pcm16_16k: bytes) -> None:
        if not self._ws or self._closed or not pcm16_16k:
            return
        payload = {
            "realtimeInput": {
                "mediaChunks": [
                    {
                        "mimeType": "audio/pcm;rate=16000",
                        "data": base64.b64encode(pcm16_16k).decode("ascii"),
                    }
                ]
            }
        }
        await self._ws.send(json.dumps(payload))

    async def send_video_jpeg(self, jpeg_bytes: bytes) -> None:
        if not self._ws or self._closed or not jpeg_bytes:
            return
        payload = {
            "realtimeInput": {
                "mediaChunks": [
                    {
                        "mimeType": "image/jpeg",
                        "data": base64.b64encode(jpeg_bytes).decode("ascii"),
                    }
                ]
            }
        }
        await self._ws.send(json.dumps(payload))

    async def send_text(self, text: str) -> None:
        if not self._ws or self._closed or not text.strip():
            return
        clean = text.strip()
        await self._ws.send(json.dumps({
            "clientContent": {
                "turns": [{"role": "user", "parts": [{"text": clean}]}],
                "turnComplete": True,
            }
        }, ensure_ascii=False))
        await self.emit_json(transcript_event("user", clean, mode="replace", final=True, turn_id=f"u-{uuid.uuid4().hex[:6]}"))

    async def send_image(self, mime_type: str, base64_data: str, prompt: str = "") -> None:
        if not self._ws or self._closed or not base64_data:
            return
        raw_b64 = base64_data.split(",", 1)[1] if "," in base64_data else base64_data
        parts: Any = [{"inlineData": {"mimeType": mime_type or "image/jpeg", "data": raw_b64}}]
        text_prompt = (prompt or "请结合这张图片回答我。").strip()
        parts.append({"text": text_prompt})
        await self._ws.send(json.dumps({
            "clientContent": {
                "turns": [{"role": "user", "parts": parts}],
                "turnComplete": True,
            }
        }, ensure_ascii=False))
        await self.emit_json(transcript_event("user", f"[图片] {text_prompt}", mode="replace", final=True, turn_id=f"u-{uuid.uuid4().hex[:6]}"))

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
