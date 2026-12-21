"""Unit & mock-WebSocket protocol tests for OmniLive gateway and all 6 adapters."""
from __future__ import annotations

import asyncio
import json
import struct
from pathlib import Path
from unittest.mock import patch

import pytest
from aiohttp.test_utils import TestClient, TestServer

from server.audio_utils import pcm16_duration_ms, resample_pcm16_mono
from server.config_store import ConfigStore, mask_secret, resolve_moss_endpoints
from server.main import create_app
from server.phone_controller import (
    AndroidAdbDriver,
    PhoneController,
    get_gemini_tools,
    get_moss_tools,
    get_openai_tools,
    is_action_sensitive,
    resolve_app_target,
)
from server.protocol import (
    BIN_UP_AUDIO_PCM16,
    BIN_UP_SCREEN_AUDIO,
    BIN_UP_VIDEO_ENCODED,
    parse_encoded_video_frame,
    parse_screen_audio_frame,
)
from server.providers import ADAPTER_REGISTRY, create_adapter
from server.providers.doubao_realtime import (
    EV_CONNECTION_STARTED,
    EV_SESSION_STARTED,
    EV_START_CONNECTION,
    EV_START_SESSION,
    MSG_FULL_CLIENT_REQUEST,
    MSG_FULL_SERVER_RESPONSE,
    decode_doubao_frame,
    encode_doubao_frame,
)
from server.providers.moss_live import MossLiveAdapter


class FakeUpstreamWS:
    """In-memory mock WebSocket to test full adapter state machines deterministically."""

    def __init__(self, script_fn):
        self.sent = []
        self._incoming = asyncio.Queue()
        self._script_fn = script_fn
        self.closed = False

    async def send(self, data):
        self.sent.append(data)
        await self._script_fn(data, self._incoming)

    async def close(self):
        self.closed = True
        await self._incoming.put(None)

    def __aiter__(self):
        return self

    async def __anext__(self):
        item = await self._incoming.get()
        if item is None:
            raise StopAsyncIteration
        return item


def test_resolve_moss_endpoints():
    eps = resolve_moss_endpoints("https://platform.moss.cn/")
    assert eps["api_base_url"] == "https://api.mosi.cn"
    assert eps["ws_url"] == "wss://api.mosi.cn/v1/realtime"

    custom = resolve_moss_endpoints("wss://proxy.example.com/custom/realtime")
    assert custom["ws_url"] == "wss://proxy.example.com/custom/realtime"
    assert custom["api_base_url"] == "https://proxy.example.com"


def test_mask_secret_and_resample_pcm16():
    assert "••••" in mask_secret("sk-example-dummy-1234567890abcdef")
    assert mask_secret("") == ""

    # 20ms of 16kHz mono PCM16 = 320 samples = 640 bytes
    src = struct.pack("<320h", *([1000, -1000] * 160))
    assert round(pcm16_duration_ms(src, 16000), 1) == 20.0

    up = resample_pcm16_mono(src, 16000, 24000)
    assert len(up) == 480 * 2  # 20ms @ 24kHz
    down = resample_pcm16_mono(up, 24000, 16000)
    assert len(down) == 320 * 2


def test_encoded_video_frame_parser():
    header = struct.pack("<BQB", 0, 160000, 1)
    src, samples, flags, body = parse_encoded_video_frame(header + b"VP8DATA")
    assert src == "camera"
    assert samples == 160000
    assert flags == 1
    assert body == b"VP8DATA"


def test_doubao_v3_binary_frame_roundtrip():
    payload = json.dumps({"hello": "doubao"}).encode("utf-8")
    raw = encode_doubao_frame(
        MSG_FULL_CLIENT_REQUEST,
        EV_START_SESSION,
        payload,
        session_id="sess-123",
    )
    decoded = decode_doubao_frame(raw)
    assert decoded["message_type"] == MSG_FULL_CLIENT_REQUEST
    assert decoded["event_id"] == EV_START_SESSION
    assert decoded["session_id"] == "sess-123"
    assert decoded["payload"] == {"hello": "doubao"}


def test_all_six_providers_registered():
    expected = {
        "moss_live",
        "gemini_live",
        "openai_realtime",
        "qwen_omni",
        "doubao_realtime",
        "custom_realtime",
    }
    assert set(ADAPTER_REGISTRY.keys()) == expected


@pytest.mark.asyncio
async def test_moss_adapter_full_protocol_flow():
    events = []
    audio_out = []

    async def emit_json(ev):
        events.append(ev)

    async def emit_audio(pcm, meta):
        audio_out.append((pcm, meta))

    async def moss_mock_server(data, q):
        if isinstance(data, bytes):
            return
        msg = json.loads(data)
        act = msg.get("action")
        if act == "attach_session":
            await q.put(json.dumps({
                "action": "session_attached",
                "data": {"session_id": "sess-moss-1", "memory_scope": "session", "delegation": "none"},
            }))
        elif act == "change_voice":
            await q.put(json.dumps({"action": "voice_changed", "data": {"name": msg["voice_name"]}}))
        elif act == "session.update":
            await q.put(json.dumps({"action": "session.updated", "data": {"error": "", "reply_language": "zh"}}))
        elif act == "media.configure":
            await q.put(json.dumps({
                "action": "media.configured",
                "data": {
                    "error": "",
                    "output_audio": {"format": "pcm16", "sample_rate": 48000},
                    "video": {"stream": {"codec": "vp8", "fps": 10, "bitrate_kbps": 600, "max_long_side": 640}},
                },
            }))
        elif act == "response.create":
            await q.put(json.dumps({
                "action": "response.audio.context",
                "data": {"run_id": "r1", "turn_id": "t1", "chunk_id": "c1", "duration_ms": 20},
            }))
            await q.put(b"\x01\x02" * 480)
            await q.put(json.dumps({
                "action": "output.transcript.done",
                "data": {"run_id": "r1", "turn_id": "t1", "text": "你好！"},
            }))
            await q.put(json.dumps({
                "action": "response.audio.done",
                "data": {"run_id": "r1", "turn_id": "t1"},
            }))
        elif act == "session.close":
            await q.put(json.dumps({
                "action": "session.closed",
                "data": {"session_id": "sess-moss-1", "usage": {"audio_duration_ms": 1200, "video_duration_ms": 0}},
            }))
            await q.put(None)

    fake_ws = FakeUpstreamWS(moss_mock_server)

    async def fake_connect(*_args, **_kwargs):
        return fake_ws

    adapter = MossLiveAdapter(
        {
            "api_key": "sk-test",
            "ws_url": "wss://api.mosi.cn/v1/realtime",
            "model": "moss-live-1.1",
            "voice_id": "6c3152b1-1d4f-4e49-ade3-09f447712fec",
            "reply_language": "zh",
            "instructions": "简短回答",
        },
        emit_json,
        emit_audio,
    )

    with patch("websockets.connect", side_effect=fake_connect):
        await adapter.connect()
        # Send tagged audio and encoded camera video
        await adapter.send_audio(b"\x00" * 640)
        await adapter.send_video_encoded("camera", 32000, 1, b"VP8KEY")
        # Trigger mock response & playback ack
        await adapter.send_text("你好")
        await asyncio.sleep(0.05)
        await adapter.report_playback_chunk_completed("r1", "t1", "c1")
        await adapter.report_playback_completed("r1", "t1")
        await adapter.close()

    # Check binary frames prefixed with tagged-v1 tags
    bin_frames = [m for m in fake_ws.sent if isinstance(m, bytes)]
    assert bin_frames[0][0] == 0x00 and len(bin_frames[0]) == 641
    assert bin_frames[1][0] == 0x05 and bin_frames[1][10:] == b"VP8KEY"

    # Check emitted audio + transcript + usage receipt
    assert len(audio_out) == 1
    assert audio_out[0][1]["chunk_id"] == "c1"
    assert any(e.get("type") == "session.ready" and e["video_negotiated"]["codec"] == "vp8" for e in events)
    assert any(e.get("type") == "transcript" and e["text"] == "你好！" for e in events)
    assert any(e.get("type") == "session.usage" and e["usage"]["audio_duration_ms"] == 1200 for e in events)


@pytest.mark.asyncio
async def test_http_api_and_config_masking(tmp_path: Path):
    env_file = tmp_path / ".env.local"
    env_file.write_text("MOSS_API_KEY=sk-secret1234567890\n", encoding="utf-8")
    store = ConfigStore(env_path=env_file, config_path=tmp_path / "providers.local.json")
    app = create_app(config_store=store, http_port=8765, https_port=8443, https_enabled=True, lan_ip="192.168.1.9")

    async with TestClient(TestServer(app)) as client:
        resp = await client.get("/api/health")
        assert resp.status == 200
        h = await resp.json()
        assert h["ok"] is True and h["providers"] == 6

        resp = await client.get("/api/providers")
        assert resp.status == 200
        pdata = await resp.json()
        moss = next(p for p in pdata["providers"] if p["id"] == "moss_live")
        assert moss["configured"] is True
        assert moss["config"]["api_key"] == ""  # Never leak raw key!
        assert "••••" in moss["config"]["api_key_masked"]

        resp = await client.put("/api/providers/gemini_live", json={"api_key": "AIza-test-key-9999", "voice_id": "Puck"})
        assert resp.status == 200
        updated = (await resp.json())["provider"]
        assert updated["configured"] is True
        assert updated["config"]["voice_id"] == "Puck"

        resp = await client.get("/")
        assert resp.status == 200
        html = await resp.text()
        assert "OmniLive" in html

        # Phone control REST endpoints
        resp = await client.get("/api/phone/status")
        assert resp.status == 200
        pst = await resp.json()
        assert pst["enabled"] is True
        assert pst["safety_mode"] == "tiered"

        resp = await client.put("/api/phone/config", json={"mode": "ios_shortcuts", "safety_mode": "confirm_all"})
        assert resp.status == 200
        pst2 = await resp.json()
        assert pst2["mode"] == "ios_shortcuts"
        assert pst2["safety_mode"] == "confirm_all"


def test_screen_audio_parser_and_tool_schemas():
    frame = struct.pack("<Q", 48000) + (b"\x01\x00" * 320)
    samples, pcm = parse_screen_audio_frame(frame)
    assert samples == 48000
    assert len(pcm) == 640

    moss_tools = get_moss_tools()
    assert len(moss_tools) >= 8
    for t in moss_tools:
        # Enforce strict MOSS-Live read_only / execution_mode invariant
        if t["execution_mode"] == "async_query":
            assert t["read_only"] is True
        elif t["execution_mode"] == "async_effect":
            assert t["read_only"] is False

    assert len(get_openai_tools()) == len(moss_tools)
    assert len(get_gemini_tools()[0]["functionDeclarations"]) == len(moss_tools)

    pkg, scheme = resolve_app_target("微信")
    assert pkg == "com.tencent.mm" and scheme == "weixin://"
    assert is_action_sensitive("phone_open_app", {"app_name": "微信"}) is True
    assert is_action_sensitive("phone_swipe", {"direction": "up"}) is False
    assert is_action_sensitive("phone_key", {"key": "back"}) is False
    assert is_action_sensitive("phone_key", {"key": "power"}) is True


@pytest.mark.asyncio
async def test_phone_controller_tiered_confirmation_and_emergency_stop():
    pc = PhoneController(adb_driver=AndroidAdbDriver(adb_path="/nonexistent/adb"))
    pc.configure(mode="ios_shortcuts", safety_mode="tiered", enabled=True)
    emitted = []

    async def emit(ev):
        emitted.append(ev)
        if ev.get("type") == "phone.confirm_request":
            # Simulate user approving sensitive action on phone screen
            pc.resolve_confirmation(ev["request_id"], True)

    # Low-risk copy runs immediately without confirm card
    res_copy = await pc.execute_tool("phone_copy_text", {"text": "hello"}, emit)
    assert res_copy["ok"] is True
    assert not any(e.get("type") == "phone.confirm_request" for e in emitted)

    # Sensitive iOS Shortcut triggers confirm_request and executes cleanly
    res_sc = await pc.execute_tool("phone_run_shortcut", {"shortcut_name": "回家导航", "input_text": "公司"}, emit)
    assert res_sc["ok"] is True
    assert any(e.get("type") == "phone.confirm_request" for e in emitted)
    assert "shortcuts://run-shortcut?" in res_sc["action"]["url"]

    # Emergency stop blocks subsequent actions immediately
    pc.emergency_stop()
    res_blocked = await pc.execute_tool("phone_open_app", {"app_name": "微信"}, emit)
    assert res_blocked["ok"] is False
    assert res_blocked["error"] == "phone_control_disabled"


@pytest.mark.asyncio
async def test_moss_screen_share_and_tool_calling_roundtrip():
    events = []

    async def emit_json(ev):
        events.append(ev)

    async def emit_audio(_pcm, _meta):
        pass

    async def tool_exec(name, args):
        return {"ok": True, "tool": name, "echo": args}

    async def moss_mock_server(data, q):
        if isinstance(data, bytes):
            return
        msg = json.loads(data)
        act = msg.get("action")
        if act == "attach_session":
            await q.put(json.dumps({"action": "session_attached", "data": {"session_id": "s-tool"}}))
        elif act == "change_voice":
            await q.put(json.dumps({"action": "voice_changed", "data": {"name": msg["voice_name"]}}))
        elif act == "session.update":
            assert "tools" in msg["session"] and len(msg["session"]["tools"]) >= 8
            await q.put(json.dumps({"action": "session.updated", "data": {"error": "", "tools": [t["name"] for t in msg["session"]["tools"]]}}))
        elif act == "media.configure":
            await q.put(json.dumps({
                "action": "media.configured",
                "data": {"error": "", "output_audio": {"sample_rate": 48000}, "video": {"stream": {"codec": "vp8", "fps": 10}}},
            }))
        elif act == "video.state":
            # Trigger a simulated function call right after screen share turns on
            if msg.get("source") == "screen" and msg.get("enabled"):
                await q.put(json.dumps({
                    "action": "response.function_call_arguments.done",
                    "data": {"call_id": "call-42", "name": "phone_open_app", "arguments": json.dumps({"app_name": "微信"})},
                }))
        elif act == "conversation.item.create":
            item = msg["item"]
            if item.get("type") == "function_call_output":
                await q.put(json.dumps({
                    "action": "conversation.item.created",
                    "data": {"item": {"id": "it-1", "type": "function_call_output", "call_id": item["call_id"]}},
                }))
        elif act == "session.close":
            await q.put(json.dumps({"action": "session.closed", "data": {"session_id": "s-tool", "usage": {"audio_duration_ms": 500, "video_duration_ms": 200}}}))
            await q.put(None)

    fake_ws = FakeUpstreamWS(moss_mock_server)

    async def fake_connect(*_a, **_kw):
        return fake_ws

    adapter = MossLiveAdapter(
        {"api_key": "sk-test", "ws_url": "wss://api.mosi.cn/v1/realtime", "model": "moss-live-1.1", "voice_id": "v1"},
        emit_json,
        emit_audio,
        tool_executor=tool_exec,
    )

    with patch("websockets.connect", side_effect=fake_connect):
        await adapter.connect()
        await adapter.set_video_state("screen", True, audio=True)
        await adapter.set_video_focus("screen")
        await adapter.send_video_encoded("screen", 16000, 1, b"SCRVP8")
        await adapter.send_screen_audio(16000, b"\x00" * 640)
        await asyncio.sleep(0.08)
        await adapter.close()

    bin_frames = [m for m in fake_ws.sent if isinstance(m, bytes)]
    assert any(b[0] == 0x06 and b[10:] == b"SCRVP8" for b in bin_frames)
    assert any(b[0] == 0x07 and len(b) == 1 + 8 + 640 for b in bin_frames)

    text_msgs = [json.loads(m) for m in fake_ws.sent if isinstance(m, str)]
    assert any(m.get("action") == "video.state" and m.get("source") == "screen" and m.get("audio") is True for m in text_msgs)
    assert any(m.get("action") == "video.stream_focus" and m.get("source") == "screen" for m in text_msgs)
    assert any(m.get("action") == "conversation.item.create" and m["item"].get("call_id") == "call-42" for m in text_msgs)
    assert any(m.get("action") == "response.create" and m["response"].get("call_ids") == ["call-42"] for m in text_msgs)


@pytest.mark.asyncio
async def test_moss_auto_retries_transient_http_500_billing_error():
    events = []

    async def emit_json(ev):
        events.append(ev)

    async def emit_audio(_pcm, _meta):
        pass

    class FakeResp:
        status_code = 500
        headers = {"x-trace-id": "trace-xyz"}
        body = b'{"error":{"message":"billing error","type":"internal_error","code":"internal_server_error"}}'

    class FakeStatusErr(Exception):
        response = FakeResp()

    async def ok_mock(data, q):
        if isinstance(data, bytes):
            return
        act = json.loads(data).get("action")
        if act == "attach_session":
            await q.put(json.dumps({"action": "session_attached", "data": {"session_id": "s-retry"}}))
        elif act == "session.update":
            await q.put(json.dumps({"action": "session.updated", "data": {"error": ""}}))
        elif act == "media.configure":
            await q.put(json.dumps({"action": "media.configured", "data": {"error": "", "output_audio": {"sample_rate": 48000}}}))
        elif act == "session.close":
            await q.put(json.dumps({"action": "session.closed", "data": {"session_id": "s-retry", "usage": {}}}))
            await q.put(None)

    fake_ws = FakeUpstreamWS(ok_mock)
    calls = {"n": 0}

    async def flaky_connect(*_a, **_kw):
        calls["n"] += 1
        if calls["n"] == 1:
            raise FakeStatusErr("server rejected WebSocket connection: HTTP 500")
        return fake_ws

    adapter = MossLiveAdapter(
        {"api_key": "sk-test", "ws_url": "wss://api.mosi.cn/v1/realtime", "model": "moss-live-1.1", "voice_id": ""},
        emit_json,
        emit_audio,
    )

    with patch("websockets.connect", side_effect=flaky_connect), patch("asyncio.sleep", return_value=None):
        await adapter.connect()
        await adapter.close()

    assert calls["n"] == 2
    assert any(e.get("type") == "debug" and e.get("event") == "ws.retry" and "billing error" in e.get("summary", "") for e in events)
    assert any(e.get("type") == "session.ready" for e in events)

