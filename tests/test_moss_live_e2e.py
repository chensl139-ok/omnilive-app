"""Live end-to-end verification script against real MOSS-Live (api.mosi.cn).

Run directly with:
    .venv/bin/python tests/test_moss_live_e2e.py
"""
from __future__ import annotations

import asyncio
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from server.config_store import ConfigStore
from server.providers.moss_live import MossLiveAdapter, fetch_moss_voices


async def run_e2e() -> None:
    store = ConfigStore()
    cfg = store.get_provider_config("moss_live")
    assert cfg.get("api_key"), "MOSS_API_KEY missing in .env.local"

    print("1) Checking GET /v1/audio/voices ...")
    voices = await fetch_moss_voices(cfg["api_base_url"], cfg["api_key"], limit=10)
    print(f"   Fetched {len(voices)} voices. Sample: {[v['name'] for v in voices[:5]]}")
    assert len(voices) >= 2

    events = []
    audio_chunks = []

    async def emit_json(ev):
        events.append(ev)
        if ev.get("type") in ("session.ready", "transcript", "session.usage", "error", "voice.changed"):
            print("   [EVENT]", ev.get("type"), ev)

    async def emit_audio(pcm, meta):
        audio_chunks.append((len(pcm), meta))

    print("2) Connecting real WebSocket to wss://api.mosi.cn/v1/realtime?model=moss-live-1.1 ...")
    adapter = MossLiveAdapter(cfg, emit_json, emit_audio)
    await adapter.connect()

    ready = next((e for e in events if e.get("type") == "session.ready"), None)
    assert ready is not None, "Did not receive session.ready"
    print(f"   Connected! session_id={ready['session_id']}, output_sr={ready['output_sample_rate']}, video={ready['video_negotiated']}")

    # Send 400ms of silence PCM16 16kHz (tagged-v1 0x00 prefix) to confirm binary audio uplink
    print("3) Streaming 400ms silence PCM16 frames (tagged-v1) & sending test prompt ...")
    for _ in range(10):
        await adapter.send_audio(b"\x00" * 1280)
        await asyncio.sleep(0.02)

    await adapter.send_text("你好，请用一句话简短打个招呼。")

    # Wait up to 10s for first assistant audio + transcript
    deadline = asyncio.get_running_loop().time() + 10.0
    got_reply = False
    while asyncio.get_running_loop().time() < deadline:
        if any(e.get("type") == "audio.done" for e in events):
            got_reply = True
            break
        await asyncio.sleep(0.1)

    print(f"   Received {len(audio_chunks)} audio chunks, reply_done={got_reply}")
    assert len(audio_chunks) > 0, "Expected at least one downstream PCM audio chunk from MOSS-Live"

    # Acknowledge playback of received chunks and close gracefully to verify usage receipt
    for _, meta in audio_chunks:
        await adapter.report_playback_chunk_completed(meta["run_id"], meta["turn_id"], meta["chunk_id"])
    last_meta = audio_chunks[-1][1]
    await adapter.report_playback_completed(last_meta["run_id"], last_meta["turn_id"])

    print("4) Sending session.close and waiting for session.closed usage receipt ...")
    await adapter.close()

    usage_ev = next((e for e in events if e.get("type") == "session.usage"), None)
    assert usage_ev is not None, "Expected session.closed usage receipt"
    print("   E2E PASS! Usage receipt:", usage_ev["usage"])


if __name__ == "__main__":
    asyncio.run(run_e2e())
