"""MOSS-Live (moss-live-1.1 / 1.0 & simultaneous interpretation) WebSocket adapter.

Strictly implements the official https://platform.moss.cn/docs/reference/moss-live spec:
- Endpoint: wss://api.mosi.cn/v1/realtime?model=moss-live-1.1 (or /v1/realtime/interpret)
- Auth: Authorization: Bearer <API_KEY>
- Handshake: attach_session -> session_attached -> change_voice -> session.update
  -> client_context.update -> media.mode(tagged-v1) -> media.configure -> media.configured
- Binary framing (tagged-v1):
    0x00 + 16kHz mono PCM16 S16LE
    0x05 + u64LE(capture_samples) + u8(flags) + encoded VP8/H.264 camera frame
    0x06 + u64LE(capture_samples) + u8(flags) + encoded screen frame
- Playback acknowledgements: playback.chunk.completed, playback.completed, playback.stopped
- Graceful close: session.close -> wait up to 5s for session.closed usage receipt.
"""
from __future__ import annotations

import asyncio
import json
import struct
import uuid
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlencode

import aiohttp
import websockets

from server.audio_utils import build_ws_connect_kwargs, create_tls_context, pcm16_duration_ms
from server.phone_controller import get_moss_tools
from server.providers.base import LiveProviderAdapter, ToolExecutorFn
from server.protocol import EmitAudioFn, EmitJsonFn, transcript_event

VALID_REPLY_LANGUAGES = {
    "zh", "en", "ja", "ko", "de", "fr", "es", "ru", "it", "pt", "tr", "el", "id", "ms"
}


async def fetch_moss_voices(api_base_url: str, api_key: str, limit: int = 30) -> List[Dict[str, str]]:
    """Query available MOSS voices from GET /v1/audio/voices (bounded pagination to avoid rate-limit bursts)."""
    defaults = [
        {"id": "6c3152b1-1d4f-4e49-ade3-09f447712fec", "name": "暖暖（官方女声）", "source": "preset"},
        {"id": "6cc93520-3207-4f7a-bca9-2d560b9c306b", "name": "沐沐（官方男声）", "source": "preset"},
    ]
    if not api_key:
        return defaults

    voices: List[Dict[str, str]] = list(defaults)
    seen = {v["id"] for v in voices}
    base = api_base_url.rstrip("/")
    headers = {"Authorization": f"Bearer {api_key}"}
    ssl_ctx = create_tls_context()
    cursor: Optional[str] = None
    max_pages = max(1, (limit + 19) // 20)

    timeout = aiohttp.ClientTimeout(total=12)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        for _ in range(min(max_pages, 3)):
            params: Dict[str, str] = {"limit": "20"}
            if cursor:
                params["after"] = cursor
            url = f"{base}/v1/audio/voices?{urlencode(params)}"
            async with session.get(url, headers=headers, ssl=ssl_ctx) as resp:
                if resp.status != 200:
                    break
                payload = await resp.json()
            for item in payload.get("data") or []:
                vid = item.get("id")
                name = item.get("name") or vid
                if vid and vid not in seen:
                    seen.add(vid)
                    voices.append({"id": vid, "name": name, "source": "account"})
                if len(voices) >= limit:
                    break
            if not payload.get("has_more") or len(voices) >= limit:
                break
            cursor = payload.get("next_cursor") or payload.get("last_id")
            if not cursor:
                break
    return voices


class MossLiveAdapter(LiveProviderAdapter):
    provider_id = "moss_live"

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
        self._session_id: Optional[str] = None
        self._output_sample_rate: int = 48000
        self._tagged_v1: bool = False
        self._video_negotiated: Optional[Dict[str, Any]] = None
        self._pending_audio_ctx: Optional[Dict[str, Any]] = None
        self._active_run: Optional[Tuple[str, str]] = None
        self._closed_event = asyncio.Event()
        self._attached_event = asyncio.Event()
        self._configured_event = asyncio.Event()
        self._voice_event = asyncio.Event()
        self._updated_event = asyncio.Event()
        self._item_created_futures: Dict[str, asyncio.Future] = {}
        self._call_created_futures: Dict[str, asyncio.Future] = {}
        self._seen_call_ids: set = set()
        self._tool_tasks: Dict[str, asyncio.Task] = {}
        self._is_interpret: bool = False
        self._init_error: Optional[str] = None

    def _build_ws_url(self) -> str:
        raw_model = str(self.config.get("model") or "moss-live-1.1").strip()
        ws_base = str(self.config.get("ws_url") or "wss://api.mosi.cn/v1/realtime").rstrip("/")

        if raw_model.endswith(":interpret"):
            self._is_interpret = True
            model = raw_model.split(":", 1)[0] or "moss-live-1.1"
            base_root = ws_base.replace("/v1/realtime", "")
            params = {
                "model": model,
                "source": "zh",
                "target": "en",
                "bidirectional": "1",
            }
            if self.config.get("voice_id"):
                params["voice"] = str(self.config["voice_id"])
            return f"{base_root}/v1/realtime/interpret?{urlencode(params)}"

        self._is_interpret = False
        sep = "&" if "?" in ws_base else "?"
        return f"{ws_base}{sep}{urlencode({'model': raw_model})}"

    async def _send_json(self, obj: Dict[str, Any], log_summary: str = "") -> None:
        if not self._ws or self._closed:
            return
        action = obj.get("action", "json")
        await self._ws.send(json.dumps(obj, ensure_ascii=False))
        if action not in ("playback.chunk.completed",):
            await self.debug("out", action, log_summary or json.dumps(obj, ensure_ascii=False)[:220])

    async def connect(self) -> None:
        api_key = str(self.config.get("api_key") or "").strip()
        if not api_key:
            raise ValueError("MOSS-Live API Key 未配置，请在设置中填写。")

        url = self._build_ws_url()
        await self.set_status("connecting", f"正在连接 MOSS-Live ({self.config.get('model')})...")
        await self.debug("sys", "ws.connect", url)

        kwargs = build_ws_connect_kwargs(
            headers={"Authorization": f"Bearer {api_key}"},
            ssl_context=create_tls_context(),
        )
        last_exc: Optional[Exception] = None
        max_attempts = 3
        for attempt in range(max_attempts):
            try:
                self._ws = await websockets.connect(url, **kwargs)
                last_exc = None
                break
            except Exception as exc:
                last_exc = exc
                resp = getattr(exc, "response", None)
                status_code = getattr(resp, "status_code", None)
                trace_id = resp.headers.get("x-trace-id", "") if resp is not None else ""
                raw_body = ""
                upstream_msg = ""
                if resp is not None and getattr(resp, "body", None):
                    raw_body = resp.body.decode("utf-8", errors="ignore").strip()
                    try:
                        parsed = json.loads(raw_body)
                        upstream_msg = str((parsed.get("error") or {}).get("message") or raw_body)
                    except Exception:
                        upstream_msg = raw_body

                retryable = status_code in (429, 500, 502, 503, 504)
                if retryable and attempt < max_attempts - 1:
                    delay = 0.8 if attempt == 0 else 1.8
                    detail = f"HTTP {status_code}" + (f" ({upstream_msg})" if upstream_msg else "")
                    await self.debug("sys", "ws.retry", f"上游瞬时异常 {detail}，{delay}s 后自动重试 ({attempt + 2}/{max_attempts})")
                    await self.set_status("connecting", f"MOSS 服务瞬时波动 ({detail})，正在自动重试 ({attempt + 2}/{max_attempts})...")
                    await asyncio.sleep(delay)
                    continue

                trace_suffix = f" [trace: {trace_id}]" if trace_id else ""
                msg_suffix = f"：{upstream_msg}" if upstream_msg else ""
                if status_code == 402:
                    raise RuntimeError(f"MOSS 平台计费/额度拦截 (HTTP 402{msg_suffix})，请到 platform.moss.cn 检查余额或稍后重试{trace_suffix}") from exc
                if status_code == 429:
                    raise RuntimeError(f"MOSS 平台限流或并发已达上限 (HTTP 429{msg_suffix})，请关闭其他会话或稍等几秒重试{trace_suffix}") from exc
                if status_code in (401, 403):
                    raise RuntimeError(f"MOSS API Key 鉴权失败 (HTTP {status_code}{msg_suffix})，请检查设置中的 Key 是否有效{trace_suffix}") from exc
                if status_code and status_code >= 500:
                    raise RuntimeError(f"MOSS 平台服务端异常 (HTTP {status_code}{msg_suffix})，这是 api.mosi.cn 远端临时故障，请稍后重试{trace_suffix}") from exc
                raise
        if last_exc is not None:
            raise last_exc
        self._reader_task = asyncio.create_task(self._read_loop())

        # Step 1: attach_session
        await self._send_json({"action": "attach_session", "session_id": None})
        await asyncio.wait_for(self._attached_event.wait(), timeout=15.0)
        if self._init_error:
            raise RuntimeError(self._init_error)

        # Step 2: Optional voice + session.update (standard dialogue mode only)
        if not self._is_interpret:
            voice_id = str(self.config.get("voice_id") or "").strip()
            if voice_id:
                self._voice_event.clear()
                await self._send_json({"action": "change_voice", "voice_name": voice_id})
                try:
                    await asyncio.wait_for(self._voice_event.wait(), timeout=5.0)
                except asyncio.TimeoutError:
                    await self.debug("sys", "voice.timeout", "音色切换超时，使用默认音色继续")

            session_payload = self._build_session_update_payload(self.config)
            if session_payload:
                self._updated_event.clear()
                await self._send_json({"action": "session.update", "session": session_payload})
                try:
                    await asyncio.wait_for(self._updated_event.wait(), timeout=8.0)
                except asyncio.TimeoutError:
                    await self.debug("sys", "session.update.timeout", "session.update 确认超时，继续初始化")

            # Report client timezone for accurate time/date answers
            tz = str(self.config.get("time_zone") or "Asia/Shanghai")
            await self._send_json({
                "action": "client_context.update",
                "context": {"time_zone": tz},
            })

        # Step 3: Enable tagged-v1 so audio (0x00) and video (0x05/0x06) share the WebSocket cleanly
        await self._send_json({"action": "media.mode", "binary_protocol": "tagged-v1"})
        self._tagged_v1 = True

        # Step 4: Negotiate audio & video codecs
        self._configured_event.clear()
        media_cfg: Dict[str, Any] = {
            "action": "media.configure",
            "output_audio": {"format": "pcm16", "sample_rate": 48000},
            "input_audio": {"format": "pcm16"},
            "playback": "client",
        }
        if not self._is_interpret:
            requested_codecs = self.config.get("video_codecs") or ["vp8", "h264"]
            media_cfg["video"] = {
                "stream": {
                    "codecs": requested_codecs,
                    "fps": 10,
                    "bitrate_kbps": 600,
                    "keyframe_interval_ms": 4000,
                    "max_long_side": 640,
                },
                "interval_ms": 1000,
                "max_long_side": 512,
                "jpeg_quality": 0.75,
            }
        await self._send_json(media_cfg)
        try:
            await asyncio.wait_for(self._configured_event.wait(), timeout=8.0)
        except asyncio.TimeoutError:
            await self.debug("sys", "media.configure.timeout", "使用默认 48kHz PCM 继续")

        # Enable mic state on server side
        await self._send_json({"action": "mic_state", "enabled": True})

        await self.emit_json({
            "type": "session.ready",
            "provider": self.provider_id,
            "session_id": self._session_id,
            "input_sample_rate": 16000,
            "output_sample_rate": self._output_sample_rate,
            "video_negotiated": self._video_negotiated,
            "capabilities": {
                "video_stream": bool(self._video_negotiated and self._video_negotiated.get("codec")),
                "screen_share": bool(self._video_negotiated and self._video_negotiated.get("codec")),
                "screen_audio": True,
                "video_snapshot": not self._is_interpret,
                "phone_control": bool(self.tool_executor and not self._is_interpret),
                "playback_ack": True,
                "dynamic_voices": not self._is_interpret,
                "interpret_mode": self._is_interpret,
            },
        })
        await self.set_status("ready", "MOSS-Live 已连接，可直接说话、共享屏幕或语音操控手机")

    def _build_session_update_payload(self, cfg: Dict[str, Any], include_tools: bool = True) -> Dict[str, Any]:
        session: Dict[str, Any] = {}
        persona_name = str(cfg.get("persona_name") or "").strip()
        instructions = str(cfg.get("instructions") or "").strip()
        if persona_name:
            session["persona"] = {"name": persona_name}
        if include_tools and self.tool_executor and cfg.get("phone_control_enabled", True):
            phone_hint = (
                "\n你可以调用手机操控工具帮助用户操作手机（打开应用、打开链接、运行iPhone快捷指令、"
                "Android点击/滑动/按键/输入文字、查看手机屏幕等）。调用敏感操作时若等待用户确认，"
                "先简短告知用户请在屏幕上确认，期间可继续自然聊天。"
            )
            instructions = (instructions + phone_hint).strip()
            session["tools"] = get_moss_tools()
        if instructions:
            session["instructions"] = instructions[:16000]
        reply_lang = str(cfg.get("reply_language") or "").strip().lower()
        if reply_lang in VALID_REPLY_LANGUAGES:
            session["reply_language"] = reply_lang
        elif reply_lang == "auto":
            session["reply_language"] = "auto"
        scenario = str(cfg.get("scenario_preset") or "").strip().lower()
        if scenario in ("eager", "normal", "cautious"):
            session["scenario"] = {"preset": scenario}
        idle_s = cfg.get("idle_timeout_s")
        if isinstance(idle_s, (int, float)) and 5 <= idle_s <= 60:
            session["idle_timeout_s"] = int(idle_s)
        return session

    async def _read_loop(self) -> None:
        try:
            async for packet in self._ws:
                if isinstance(packet, (bytes, bytearray)):
                    await self._handle_binary(bytes(packet))
                else:
                    await self._handle_text(packet)
        except websockets.ConnectionClosed as exc:
            await self.debug("sys", "ws.closed", f"code={exc.code} reason={exc.reason}")
            if not self._closed:
                await self.set_status("closed", f"连接已断开 (code {exc.code})")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            await self.debug("sys", "ws.error", repr(exc))
            if not self._closed:
                await self.emit_error("moss_ws_error", str(exc))
        finally:
            self._attached_event.set()
            self._configured_event.set()
            self._voice_event.set()
            self._updated_event.set()
            self._closed_event.set()

    async def _handle_binary(self, pcm_bytes: bytes) -> None:
        ctx = self._pending_audio_ctx or {}
        self._pending_audio_ctx = None
        run_id = ctx.get("run_id") or (self._active_run[0] if self._active_run else "run")
        turn_id = ctx.get("turn_id") or (self._active_run[1] if self._active_run else "turn")
        chunk_id = ctx.get("chunk_id") or str(uuid.uuid4())[:8]
        duration_ms = ctx.get("duration_ms") or round(pcm16_duration_ms(pcm_bytes, self._output_sample_rate), 1)
        await self.emit_audio(
            pcm_bytes,
            {
                "type": "audio.meta",
                "run_id": run_id,
                "turn_id": turn_id,
                "chunk_id": chunk_id,
                "sample_rate": self._output_sample_rate,
                "duration_ms": duration_ms,
                "require_ack": True,
            },
        )

    async def _handle_text(self, raw: str) -> None:
        try:
            msg = json.loads(raw)
        except Exception:
            await self.debug("in", "raw", raw[:200])
            return

        action = msg.get("action") or msg.get("type") or "unknown"
        data = msg.get("data") if isinstance(msg.get("data"), dict) else {}

        if action != "response.audio.context":
            await self.debug("in", action, json.dumps(data, ensure_ascii=False)[:260])

        if action == "session_attached":
            self._session_id = data.get("session_id")
            self._attached_event.set()

        elif action == "voice_changed":
            self._voice_event.set()
            await self.emit_json({"type": "voice.changed", "voice_id": data.get("name")})

        elif action == "session.updated":
            err = data.get("error")
            if err:
                await self.emit_error("session_update_failed", str(err))
            self._updated_event.set()

        elif action == "media.configured":
            err = data.get("error")
            if err:
                await self.debug("sys", "media.configure.warn", str(err))
            else:
                out_audio = data.get("output_audio") or {}
                if out_audio.get("sample_rate"):
                    self._output_sample_rate = int(out_audio["sample_rate"])
                video = data.get("video") or {}
                stream = video.get("stream")
                if isinstance(stream, dict) and stream.get("codec"):
                    self._video_negotiated = stream
            self._configured_event.set()

        elif action == "input.speech.started":
            await self.set_status("listening", "正在聆听...")

        elif action == "input.speech.stopped":
            await self.set_status("thinking", "思考中...")

        elif action == "input.transcript.updated":
            await self.emit_json(transcript_event(
                "user",
                data.get("text", ""),
                mode="replace",
                final=False,
                turn_id=data.get("turn"),
            ))

        elif action == "input.transcript.done":
            await self.emit_json(transcript_event(
                "user",
                data.get("text", ""),
                mode="replace",
                final=True,
                turn_id=data.get("turn"),
            ))

        elif action == "input.transcript.revised":
            await self.emit_json(transcript_event(
                "user",
                data.get("text", ""),
                mode="revise",
                final=True,
                turn_id=data.get("turn"),
            ))

        elif action == "response.created":
            run_id = data.get("run_id") or ""
            turn_id = data.get("turn_id") or run_id
            self._active_run = (run_id, turn_id)
            await self.set_status("thinking", "正在组织回复...")

        elif action == "response.audio.started":
            run_id = data.get("run_id") or ""
            turn_id = data.get("turn_id") or run_id
            self._active_run = (run_id, turn_id)
            await self.set_status("speaking", "AI 正在回复（随时可插话打断）")

        elif action == "response.audio.context":
            self._pending_audio_ctx = data

        elif action == "response.audio.done":
            await self.emit_json({
                "type": "audio.done",
                "run_id": data.get("run_id", ""),
                "turn_id": data.get("turn_id", data.get("run_id", "")),
            })

        elif action == "response.audio.stop":
            await self.emit_json({
                "type": "audio.stop",
                "run_id": data.get("run_id", ""),
                "turn_id": data.get("turn_id", data.get("run_id", "")),
                "reason": data.get("reason", "interrupted"),
            })
            await self.set_status("listening", "已打断，继续聆听...")

        elif action == "output.transcript.updated":
            await self.emit_json(transcript_event(
                "assistant",
                data.get("text", ""),
                mode="replace",
                final=False,
                turn_id=data.get("turn_id") or data.get("source_turn"),
                run_id=data.get("run_id"),
            ))

        elif action == "output.transcript.done":
            await self.emit_json(transcript_event(
                "assistant",
                data.get("text", ""),
                mode="replace",
                final=True,
                turn_id=data.get("turn_id") or data.get("source_turn"),
                run_id=data.get("run_id"),
            ))

        elif action == "response.interrupted":
            if data.get("text"):
                await self.emit_json(transcript_event(
                    "assistant",
                    data.get("text", ""),
                    mode="replace",
                    final=True,
                    turn_id=data.get("turn_id"),
                    run_id=data.get("run_id"),
                ))
            await self.set_status("ready", "对话就绪")

        elif action == "response.ended":
            await self.set_status("ready", "对话就绪")

        elif action == "conversation.item.created":
            item = data.get("item") or {}
            item_id = item.get("id")
            call_id = item.get("call_id")
            if item_id and item_id in self._item_created_futures:
                fut = self._item_created_futures.pop(item_id)
                if not fut.done():
                    fut.set_result(item)
            if call_id and call_id in self._call_created_futures:
                fut = self._call_created_futures.pop(call_id)
                if not fut.done():
                    fut.set_result(item)

        elif action == "response.function_call_arguments.done":
            call_id = str(data.get("call_id") or "")
            name = str(data.get("name") or "")
            raw_args = data.get("arguments") or "{}"
            if call_id and name and call_id not in self._seen_call_ids and self.tool_executor:
                self._seen_call_ids.add(call_id)
                task = asyncio.create_task(self._run_tool_call(call_id, name, raw_args))
                self._tool_tasks[call_id] = task

        elif action == "response.function_call.cancel_requested":
            call_id = str(data.get("call_id") or "")
            task = self._tool_tasks.pop(call_id, None)
            if task and not task.done():
                task.cancel()
            await self.debug("in", "tool.cancel", f"call_id={call_id}")

        elif action == "session.paused":
            await self.set_status("paused", f"待机中 ({data.get('reason', 'idle')})")

        elif action == "session.resumed":
            await self.set_status("ready", "已唤醒")

        elif action == "session.closing":
            await self.set_status("closing", f"服务端准备关闭: {data.get('reason', '')}")

        elif action == "session.closed":
            usage = data.get("usage") or {}
            await self.emit_json({
                "type": "session.usage",
                "session_id": data.get("session_id") or self._session_id,
                "usage": usage,
            })
            self._closed_event.set()

        elif action == "error":
            err = data.get("error") or {}
            code = err.get("code") or "moss_error"
            message = err.get("message") or json.dumps(data, ensure_ascii=False)
            if not self._attached_event.is_set():
                self._init_error = f"{code}: {message}"
                self._attached_event.set()
            await self.emit_error(code, message)

    async def _run_tool_call(self, call_id: str, name: str, raw_args: Any) -> None:
        try:
            args = json.loads(raw_args) if isinstance(raw_args, str) else (raw_args or {})
            if not isinstance(args, dict):
                args = {}
        except Exception:
            args = {}

        await self.debug("sys", "tool.exec", f"{name}({json.dumps(args, ensure_ascii=False)[:180]})")
        try:
            result = await self.tool_executor(name, args)
        except asyncio.CancelledError:
            return
        except Exception as exc:
            result = {"ok": False, "error": "tool_exception", "message": str(exc)}
        finally:
            self._tool_tasks.pop(call_id, None)

        if self._closed or not self._ws:
            return

        # Strip huge base64 screenshot before stuffing into JSON tool output, and optionally attach as image item
        screenshot_url = result.pop("screenshot_data_url", None) if isinstance(result, dict) else None
        if screenshot_url:
            try:
                await self._send_json(
                    {
                        "action": "conversation.item.create",
                        "item": {
                            "type": "message",
                            "role": "user",
                            "content": [
                                {"type": "input_text", "text": "这是刚截取的手机当前屏幕画面。"},
                                {"type": "input_image", "image_url": screenshot_url},
                            ],
                        },
                    },
                    log_summary="attach phone screenshot image item",
                )
            except Exception:
                pass

        loop = asyncio.get_running_loop()
        fut: asyncio.Future = loop.create_future()
        self._call_created_futures[call_id] = fut
        await self._send_json({
            "action": "conversation.item.create",
            "item": {
                "type": "function_call_output",
                "call_id": call_id,
                "output": json.dumps(result, ensure_ascii=False),
            },
        })
        try:
            await asyncio.wait_for(fut, timeout=4.0)
        except asyncio.TimeoutError:
            self._call_created_futures.pop(call_id, None)

        await self._send_json({
            "action": "response.create",
            "response": {"call_ids": [call_id]},
        })

    async def send_audio(self, pcm16_16k: bytes) -> None:
        if not self._ws or self._closed or not pcm16_16k:
            return
        frame = (b"\x00" + pcm16_16k) if self._tagged_v1 else pcm16_16k
        await self._ws.send(frame)

    async def send_screen_audio(self, capture_samples: int, pcm16_16k: bytes) -> None:
        if not self._ws or self._closed or self._is_interpret or not pcm16_16k or not self._tagged_v1:
            return
        # Official MOSS-Live 1.1 spec: 1 byte 0x07 + 8 byte uint64 LE 16kHz sample count + PCM16 S16LE
        header = struct.pack("<BQ", 0x07, int(capture_samples))
        await self._ws.send(header + pcm16_16k)

    async def send_video_encoded(
        self,
        source: str,
        capture_samples: int,
        flags: int,
        encoded_frame: bytes,
    ) -> None:
        if not self._ws or self._closed or self._is_interpret or not self._video_negotiated:
            return
        tag = 0x06 if source == "screen" else 0x05
        header = struct.pack("<BQB", tag, int(capture_samples), int(flags) & 0xFF)
        await self._ws.send(header + encoded_frame)

    async def set_mic_state(self, enabled: bool) -> None:
        await self._send_json({"action": "mic_state", "enabled": bool(enabled)})

    async def set_video_state(
        self,
        source: str,
        enabled: bool,
        codec: Optional[str] = None,
        mode: str = "stream",
        audio: Optional[bool] = None,
    ) -> None:
        if self._is_interpret:
            return
        if not self._video_negotiated and enabled:
            await self.debug("sys", "video.fallback", "未协商出实时视频编码器，改用拍照快照模式")
            return
        src = "screen" if source == "screen" else "camera"
        payload: Dict[str, Any] = {"action": "video.state", "source": src, "enabled": bool(enabled)}
        # Official spec: `audio` field is ONLY allowed when source=="screen"
        if src == "screen" and audio is not None:
            payload["audio"] = bool(audio)
        await self._send_json(payload)

    async def set_video_focus(self, source: str) -> None:
        if self._is_interpret:
            return
        src = source if source in ("camera", "screen", "auto") else "auto"
        await self._send_json({"action": "video.stream_focus", "source": src})

    async def change_voice(self, voice_id: str) -> None:
        if not voice_id or self._is_interpret:
            return
        await self._send_json({"action": "change_voice", "voice_name": voice_id})

    async def update_session(self, updates: Dict[str, Any]) -> None:
        if self._is_interpret:
            return
        # Keep tool list stable mid-session per MOSS-Live docs (omit tools on mid-session update)
        payload = self._build_session_update_payload(updates, include_tools=False)
        if payload:
            await self._send_json({"action": "session.update", "session": payload})

    async def send_text(self, text: str) -> None:
        if self._is_interpret or not text.strip():
            return
        clean = text.strip()[:8000]
        item_id = f"usr-{uuid.uuid4().hex[:12]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future = loop.create_future()
        self._item_created_futures[item_id] = fut
        await self._send_json({
            "action": "conversation.item.create",
            "item": {
                "id": item_id,
                "type": "message",
                "role": "user",
                "content": clean,
            },
        })
        await self.emit_json(transcript_event("user", clean, mode="replace", final=True, turn_id=item_id))
        try:
            await asyncio.wait_for(fut, timeout=3.0)
        except asyncio.TimeoutError:
            self._item_created_futures.pop(item_id, None)
        await self._send_json({
            "action": "response.create",
            "event_id": f"resp-{uuid.uuid4().hex[:8]}",
            "response": {
                "instructions": f"请直接自然地回复用户刚发送的这条文字消息：{clean[:2000]}",
                "interrupt": True,
            },
        })

    async def send_image(self, mime_type: str, base64_data: str, prompt: str = "") -> None:
        if self._is_interpret or not base64_data:
            return
        data_url = base64_data if base64_data.startswith("data:") else f"data:{mime_type};base64,{base64_data}"
        text_prompt = (prompt or "请描述一下我刚发给你的画面，并简短回应我。").strip()
        item_id = f"img-{uuid.uuid4().hex[:12]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future = loop.create_future()
        self._item_created_futures[item_id] = fut
        await self._send_json(
            {
                "action": "conversation.item.create",
                "item": {
                    "id": item_id,
                    "type": "message",
                    "role": "user",
                    "content": [
                        {"type": "input_text", "text": text_prompt},
                        {"type": "input_image", "image_url": data_url},
                    ],
                },
            },
            log_summary=f"input_image ({len(base64_data)} chars) + prompt: {text_prompt[:80]}",
        )
        await self.emit_json(transcript_event("user", f"[图片] {text_prompt}", mode="replace", final=True, turn_id=item_id))
        try:
            await asyncio.wait_for(fut, timeout=4.0)
        except asyncio.TimeoutError:
            self._item_created_futures.pop(item_id, None)
        await self._send_json({
            "action": "response.create",
            "event_id": f"imgresp-{uuid.uuid4().hex[:8]}",
            "response": {
                "instructions": f"请结合用户刚上传的图片回答：{text_prompt[:2000]}",
                "interrupt": True,
            },
        })

    async def report_playback_chunk_completed(self, run_id: str, turn_id: str, chunk_id: str) -> None:
        payload: Dict[str, Any] = {
            "action": "playback.chunk.completed",
            "run_id": run_id,
            "chunk_id": chunk_id,
        }
        if not self._is_interpret:
            payload["turn_id"] = turn_id
        await self._send_json(payload)

    async def report_playback_completed(self, run_id: str, turn_id: str) -> None:
        payload: Dict[str, Any] = {
            "action": "playback.completed",
            "run_id": run_id,
        }
        if not self._is_interpret:
            payload["turn_id"] = turn_id
        await self._send_json(payload)

    async def report_playback_stopped(
        self,
        run_id: str,
        turn_id: str,
        played_audio_ms: int,
        reason: str = "interrupted",
    ) -> None:
        payload: Dict[str, Any] = {
            "action": "playback.stopped",
            "run_id": run_id,
            "played_audio_ms": max(0, int(played_audio_ms)),
            "reason": reason,
        }
        if not self._is_interpret:
            payload["turn_id"] = turn_id
        await self._send_json(payload)

    async def cancel_response(self) -> None:
        if not self._is_interpret:
            await self._send_json({"action": "response.cancel"})

    async def close(self) -> None:
        if self._closed:
            return
        try:
            if self._ws is not None:
                await self._send_json({"action": "session.close"})
                try:
                    await asyncio.wait_for(self._closed_event.wait(), timeout=4.5)
                except asyncio.TimeoutError:
                    await self.debug("sys", "session.close.timeout", "等待最终用量回执超时，关闭连接")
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
