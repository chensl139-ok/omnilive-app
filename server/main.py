"""OmniLive Mobile PWA + Multi-Provider Real-Time WebSocket Gateway Server."""
from __future__ import annotations

import asyncio
import json
import os
import socket
import ssl
import subprocess
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from aiohttp import WSMsgType, web

from server.config_store import ConfigStore, PROJECT_ROOT
from server.phone_controller import PhoneController
from server.protocol import (
    BIN_UP_AUDIO_PCM16,
    BIN_UP_SCREEN_AUDIO,
    BIN_UP_VIDEO_ENCODED,
    BIN_UP_VIDEO_JPEG,
    debug_event,
    error_event,
    parse_encoded_video_frame,
    parse_screen_audio_frame,
    status_event,
)
from server.providers import create_adapter
from server.providers.base import LiveProviderAdapter
from server.providers.moss_live import fetch_moss_voices

WEB_DIR = PROJECT_ROOT / "web"
CERTS_DIR = PROJECT_ROOT / "certs"
APP_CONFIG_STORE = web.AppKey("config_store", ConfigStore)
APP_SERVER_META = web.AppKey("server_meta", dict)
APP_PHONE_CONTROLLER = web.AppKey("phone_controller", PhoneController)


def _is_usable_lan_ip(ip: str) -> bool:
    if not ip:
        return False
    # Skip loopback, link-local, and proxy TUN fake-IP ranges (198.18.0.0/15)
    if ip.startswith(("127.", "169.254.", "198.18.", "198.19.")):
        return False
    return True


def detect_lan_ip() -> str:
    """Detect real local Wi-Fi / Ethernet LAN IPv4 address for mobile phone access."""
    # Prefer real macOS physical interfaces (Wi-Fi en0 / Ethernet en1..en5)
    for iface in ("en0", "en1", "en2", "en3", "en4", "en5"):
        try:
            out = subprocess.check_output(
                ["ipconfig", "getifaddr", iface],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=1,
            ).strip()
            if _is_usable_lan_ip(out):
                return out
        except Exception:
            continue

    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.5)
        sock.connect(("8.8.8.8", 80))
        ip = sock.getsockname()[0]
        sock.close()
        if _is_usable_lan_ip(ip):
            return ip
    except Exception:
        pass
    try:
        ip = socket.gethostbyname(socket.gethostname())
        if _is_usable_lan_ip(ip):
            return ip
    except Exception:
        pass
    return "127.0.0.1"


def ensure_local_tls_cert(lan_ip: str) -> Optional[ssl.SSLContext]:
    """Generate (or reuse) a local self-signed TLS cert with SANs for localhost & LAN IP
    so iOS Safari / Android Chrome allow microphone & camera over Wi-Fi."""
    CERTS_DIR.mkdir(parents=True, exist_ok=True)
    cert_file = CERTS_DIR / "omnilive-local.crt"
    key_file = CERTS_DIR / "omnilive-local.key"
    ip_stamp = CERTS_DIR / "lan_ip.txt"

    need_gen = not (cert_file.exists() and key_file.exists())
    if not need_gen and ip_stamp.exists():
        if ip_stamp.read_text(encoding="utf-8").strip() != lan_ip:
            need_gen = True

    if need_gen:
        san = f"DNS:localhost,IP:127.0.0.1,IP:{lan_ip}"
        cmd = [
            "openssl", "req", "-x509", "-newkey", "rsa:2048",
            "-keyout", str(key_file),
            "-out", str(cert_file),
            "-days", "365",
            "-nodes",
            "-subj", f"/CN=OmniLive Local ({lan_ip})",
            "-addext", f"subjectAltName={san}",
        ]
        try:
            subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            ip_stamp.write_text(lan_ip, encoding="utf-8")
        except Exception:
            # Fallback without -addext for very old OpenSSL
            try:
                cmd_legacy = [
                    "openssl", "req", "-x509", "-newkey", "rsa:2048",
                    "-keyout", str(key_file),
                    "-out", str(cert_file),
                    "-days", "365",
                    "-nodes",
                    "-subj", f"/CN={lan_ip}",
                ]
                subprocess.run(cmd_legacy, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                ip_stamp.write_text(lan_ip, encoding="utf-8")
            except Exception:
                return None

    try:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(str(cert_file), str(key_file))
        return ctx
    except Exception:
        return None


def create_app(
    config_store: Optional[ConfigStore] = None,
    phone_controller: Optional[PhoneController] = None,
    *,
    http_port: int = 8765,
    https_port: int = 8443,
    https_enabled: bool = False,
    lan_ip: Optional[str] = None,
) -> web.Application:
    store = config_store or ConfigStore()
    phone = phone_controller or PhoneController()
    resolved_ip = lan_ip or detect_lan_ip()
    app = web.Application(client_max_size=16 * 1024 * 1024)
    app[APP_CONFIG_STORE] = store
    app[APP_PHONE_CONTROLLER] = phone
    app[APP_SERVER_META] = {
        "lan_ip": resolved_ip,
        "http_port": http_port,
        "https_port": https_port,
        "https_enabled": https_enabled,
        "http_url": f"http://localhost:{http_port}",
        "lan_http_url": f"http://{resolved_ip}:{http_port}",
        "lan_https_url": f"https://{resolved_ip}:{https_port}" if https_enabled else None,
    }
    voices_cache: Dict[str, Tuple[float, List[Dict[str, str]]]] = {}

    async def handle_health(_request: web.Request) -> web.Response:
        return web.json_response({"ok": True, "app": "OmniLive", "providers": len(store.list_public_providers())})

    async def handle_lan_info(_request: web.Request) -> web.Response:
        return web.json_response(app[APP_SERVER_META])

    async def handle_list_providers(_request: web.Request) -> web.Response:
        return web.json_response({"providers": store.list_public_providers()})

    async def handle_update_provider(request: web.Request) -> web.Response:
        provider_id = request.match_info["provider_id"]
        try:
            body = await request.json()
            if not isinstance(body, dict):
                return web.json_response({"error": "Invalid JSON body"}, status=400)
            updated = store.update_provider_config(provider_id, body)
            return web.json_response({"provider": updated})
        except ValueError as exc:
            return web.json_response({"error": str(exc)}, status=404)
        except Exception as exc:
            return web.json_response({"error": str(exc)}, status=400)

    async def handle_moss_voices(request: web.Request) -> web.Response:
        cfg = store.get_provider_config("moss_live")
        api_key = request.headers.get("X-Moss-Api-Key") or cfg.get("api_key", "")
        api_base = cfg.get("api_base_url", "https://api.mosi.cn")
        force = request.query.get("refresh") == "1"
        cache_key = f"{api_base}:{api_key[:8]}"
        cached = voices_cache.get(cache_key)
        if not force and cached and (time.time() - cached[0] < 120):
            return web.json_response({"voices": cached[1], "live_fetched": bool(api_key), "cached": True})
        try:
            voices = await fetch_moss_voices(api_base, api_key, limit=40 if force else 22)
            voices_cache[cache_key] = (time.time(), voices)
            return web.json_response({"voices": voices, "live_fetched": bool(api_key)})
        except Exception as exc:
            fallback = await fetch_moss_voices(api_base, "")
            return web.json_response({"voices": fallback, "live_fetched": False, "warning": str(exc)})

    async def handle_phone_status(_request: web.Request) -> web.Response:
        return web.json_response(await phone.get_full_status())

    async def handle_phone_config(request: web.Request) -> web.Response:
        try:
            body = await request.json()
            phone.configure(
                enabled=body.get("enabled"),
                mode=body.get("mode"),
                safety_mode=body.get("safety_mode"),
            )
            return web.json_response(await phone.get_full_status())
        except Exception as exc:
            return web.json_response({"error": str(exc)}, status=400)

    async def handle_phone_emergency_stop(_request: web.Request) -> web.Response:
        phone.emergency_stop()
        return web.json_response(await phone.get_full_status())

    async def handle_adb_connect(request: web.Request) -> web.Response:
        try:
            body = await request.json()
            pair_addr = str(body.get("pair_address") or "").strip()
            pair_code = str(body.get("pair_code") or "").strip()
            if pair_addr and pair_code:
                pair_res = await phone.adb.pair_wireless(pair_addr, pair_code)
                if not pair_res.get("ok"):
                    return web.json_response(pair_res, status=400)
            addr = str(body.get("address") or "").strip()
            res = await phone.adb.connect_wireless(addr) if addr else {"ok": True, "message": "配对成功"}
            st = await phone.get_full_status()
            return web.json_response({**res, "status": st})
        except Exception as exc:
            return web.json_response({"ok": False, "message": str(exc)}, status=400)

    async def handle_phone_manual_action(request: web.Request) -> web.Response:
        try:
            body = await request.json()
            tool_name = str(body.get("tool") or "")
            args = body.get("args") if isinstance(body.get("args"), dict) else {}
            events: List[Dict[str, Any]] = []

            async def collect(ev: Dict[str, Any]) -> None:
                events.append(ev)

            # Manual user-clicked test actions bypass confirmation dialog
            prev_safety = phone.safety_mode
            prev_enabled = phone.enabled
            phone.safety_mode = "auto_all"
            phone.enabled = True
            try:
                res = await phone.execute_tool(tool_name, args, collect)
            finally:
                phone.safety_mode = prev_safety
                phone.enabled = prev_enabled
            return web.json_response({"result": res, "events": events})
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=400)

    async def handle_phone_screen_png(_request: web.Request) -> web.Response:
        serial = await phone.adb.get_primary_serial()
        if not serial:
            return web.json_response({"error": "未检测到已连接的 Android ADB 设备"}, status=404)
        try:
            png = await phone.adb.capture_screen_png(serial)
            return web.Response(
                body=png,
                content_type="image/png",
                headers={"Cache-Control": "no-store"},
            )
        except Exception as exc:
            return web.json_response({"error": str(exc)}, status=500)

    async def handle_live_ws(request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(max_msg_size=16 * 1024 * 1024, heartbeat=30.0)
        await ws.prepare(request)

        send_lock = asyncio.Lock()
        adapter: Optional[LiveProviderAdapter] = None

        async def emit_json(payload: Dict[str, Any]) -> None:
            if ws.closed:
                return
            async with send_lock:
                if not ws.closed:
                    await ws.send_str(json.dumps(payload, ensure_ascii=False))

        async def emit_audio(pcm_bytes: bytes, meta: Dict[str, Any]) -> None:
            if ws.closed:
                return
            async with send_lock:
                if not ws.closed:
                    await ws.send_str(json.dumps(meta, ensure_ascii=False))
                    await ws.send_bytes(pcm_bytes)

        async def cleanup_adapter() -> None:
            nonlocal adapter
            if adapter is not None:
                cur = adapter
                adapter = None
                try:
                    await cur.close()
                except Exception:
                    pass

        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                    except Exception:
                        await emit_json(error_event("bad_json", "Invalid JSON message"))
                        continue

                    mtype = data.get("type", "")

                    if mtype == "ping":
                        await emit_json({"type": "pong", "ts": data.get("ts")})
                        continue

                    if mtype == "session.start":
                        await cleanup_adapter()
                        provider_id = str(data.get("provider") or "moss_live")
                        overrides = data.get("config") if isinstance(data.get("config"), dict) else {}
                        try:
                            resolved_cfg = store.get_provider_config(provider_id, overrides)
                            if isinstance(data.get("video_codecs"), list) and data["video_codecs"]:
                                resolved_cfg["video_codecs"] = data["video_codecs"]
                            if data.get("time_zone"):
                                resolved_cfg["time_zone"] = str(data["time_zone"])
                            resolved_cfg["phone_control_enabled"] = phone.enabled

                            async def run_phone_tool(tname: str, targs: Dict[str, Any]) -> Dict[str, Any]:
                                return await phone.execute_tool(tname, targs, emit_json)

                            adapter = create_adapter(
                                provider_id,
                                resolved_cfg,
                                emit_json,
                                emit_audio,
                                tool_executor=run_phone_tool,
                            )
                            await adapter.connect()
                        except Exception as exc:
                            print(f"[OmniLive] session.start failed ({provider_id}): {exc}", flush=True)
                            await cleanup_adapter()
                            await emit_json(error_event("connect_failed", str(exc)))
                            await emit_json(status_event("closed", f"连接失败: {exc}"))
                        continue

                    if mtype == "session.stop":
                        await emit_json(status_event("closing", "正在挂断并等待服务端回执..."))
                        await cleanup_adapter()
                        await emit_json(status_event("closed", "通话已结束"))
                        continue

                    if mtype == "phone.confirm_reply":
                        phone.resolve_confirmation(
                            str(data.get("request_id") or ""),
                            bool(data.get("approved", False)),
                            data.get("client_result"),
                        )
                        continue

                    if mtype == "phone.emergency_stop":
                        phone.emergency_stop()
                        if adapter is not None:
                            await adapter.cancel_response()
                        await emit_json({"type": "phone.status_changed", "settings": phone.get_settings()})
                        continue

                    if adapter is None:
                        continue

                    if mtype == "mic.state":
                        await adapter.set_mic_state(bool(data.get("enabled", True)))
                    elif mtype == "video.state":
                        await adapter.set_video_state(
                            str(data.get("source") or "camera"),
                            bool(data.get("enabled", False)),
                            codec=data.get("codec"),
                            mode=str(data.get("mode") or "stream"),
                            audio=data.get("audio"),
                        )
                    elif mtype == "video.focus":
                        await adapter.set_video_focus(str(data.get("source") or "auto"))
                    elif mtype == "voice.change":
                        await adapter.change_voice(str(data.get("voice_id") or ""))
                    elif mtype == "session.update":
                        await adapter.update_session(data)
                    elif mtype == "text.send":
                        await adapter.send_text(str(data.get("text") or ""))
                    elif mtype == "image.send":
                        await adapter.send_image(
                            str(data.get("mime_type") or "image/jpeg"),
                            str(data.get("data") or ""),
                            str(data.get("prompt") or ""),
                        )
                    elif mtype == "playback.chunk.completed":
                        await adapter.report_playback_chunk_completed(
                            str(data.get("run_id") or ""),
                            str(data.get("turn_id") or ""),
                            str(data.get("chunk_id") or ""),
                        )
                    elif mtype == "playback.completed":
                        await adapter.report_playback_completed(
                            str(data.get("run_id") or ""),
                            str(data.get("turn_id") or ""),
                        )
                    elif mtype == "playback.stopped":
                        await adapter.report_playback_stopped(
                            str(data.get("run_id") or ""),
                            str(data.get("turn_id") or ""),
                            int(data.get("played_audio_ms") or 0),
                            str(data.get("reason") or "interrupted"),
                        )
                    elif mtype == "response.cancel":
                        await adapter.cancel_response()

                elif msg.type == WSMsgType.BINARY:
                    if adapter is None or not msg.data:
                        continue
                    raw: bytes = msg.data
                    tag = raw[0]
                    body = raw[1:]
                    try:
                        if tag == BIN_UP_AUDIO_PCM16:
                            await adapter.send_audio(body)
                        elif tag == BIN_UP_VIDEO_ENCODED:
                            source, capture_samples, flags, encoded = parse_encoded_video_frame(body)
                            await adapter.send_video_encoded(source, capture_samples, flags, encoded)
                        elif tag == BIN_UP_VIDEO_JPEG:
                            await adapter.send_video_jpeg(body)
                        elif tag == BIN_UP_SCREEN_AUDIO:
                            capture_samples, pcm = parse_screen_audio_frame(body)
                            await adapter.send_screen_audio(capture_samples, pcm)
                    except Exception as exc:
                        await emit_json(debug_event("sys", adapter.provider_id, "media.send.err", str(exc)))

                elif msg.type == WSMsgType.ERROR:
                    break
        finally:
            await cleanup_adapter()

        return ws

    async def handle_index(_request: web.Request) -> web.FileResponse:
        return web.FileResponse(
            WEB_DIR / "index.html",
            headers={"Cache-Control": "no-cache"},
        )

    async def handle_sw(_request: web.Request) -> web.FileResponse:
        return web.FileResponse(
            WEB_DIR / "sw.js",
            headers={
                "Cache-Control": "no-cache",
                "Service-Worker-Allowed": "/",
                "Content-Type": "application/javascript; charset=utf-8",
            },
        )

    async def handle_manifest(_request: web.Request) -> web.FileResponse:
        return web.FileResponse(
            WEB_DIR / "manifest.webmanifest",
            headers={
                "Cache-Control": "no-cache",
                "Content-Type": "application/manifest+json; charset=utf-8",
            },
        )

    async def handle_download_apk(_request: web.Request) -> web.StreamResponse:
        for name in ("OmniLive-android-v1.0.2.apk", "OmniLive-android-latest.apk"):
            apk_path = PROJECT_ROOT / name
            if apk_path.exists():
                return web.FileResponse(
                    apk_path,
                    headers={
                        "Content-Type": "application/vnd.android.package-archive",
                        "Content-Disposition": f'attachment; filename="{name}"',
                        "Cache-Control": "no-cache",
                    },
                )
        return web.json_response({"error": "APK 尚未构建"}, status=404)

    app.router.add_get("/api/health", handle_health)
    app.router.add_get("/download/OmniLive-android.apk", handle_download_apk)
    app.router.add_get("/api/lan-info", handle_lan_info)
    app.router.add_get("/api/providers", handle_list_providers)
    app.router.add_put("/api/providers/{provider_id}", handle_update_provider)
    app.router.add_get("/api/voices/moss", handle_moss_voices)
    app.router.add_get("/api/phone/status", handle_phone_status)
    app.router.add_put("/api/phone/config", handle_phone_config)
    app.router.add_post("/api/phone/emergency-stop", handle_phone_emergency_stop)
    app.router.add_post("/api/phone/adb/connect", handle_adb_connect)
    app.router.add_post("/api/phone/manual-action", handle_phone_manual_action)
    app.router.add_get("/api/phone/screen.png", handle_phone_screen_png)
    app.router.add_get("/ws/live", handle_live_ws)
    app.router.add_get("/", handle_index)
    app.router.add_get("/sw.js", handle_sw)
    app.router.add_get("/manifest.webmanifest", handle_manifest)
    app.router.add_static("/css", WEB_DIR / "css")
    app.router.add_static("/js", WEB_DIR / "js")
    app.router.add_static("/icons", WEB_DIR / "icons")

    return app


async def serve() -> None:
    http_port = int(os.environ.get("OMNILIVE_HTTP_PORT", "8765"))
    https_port = int(os.environ.get("OMNILIVE_HTTPS_PORT", "8443"))
    lan_ip = detect_lan_ip()
    ssl_ctx = ensure_local_tls_cert(lan_ip)

    app = create_app(
        http_port=http_port,
        https_port=https_port,
        https_enabled=ssl_ctx is not None,
        lan_ip=lan_ip,
    )
    runner = web.AppRunner(app)
    await runner.setup()

    http_site = web.TCPSite(runner, "0.0.0.0", http_port)
    await http_site.start()

    https_site = None
    if ssl_ctx is not None:
        https_site = web.TCPSite(runner, "0.0.0.0", https_port, ssl_context=ssl_ctx)
        await https_site.start()

    print("=" * 60)
    print("  OmniLive 多厂商实时多模态手机 App 网关已启动")
    print("=" * 60)
    print(f"  本机打开 (Chrome/Safari):  http://localhost:{http_port}")
    if https_site is not None:
        print(f"  手机同 Wi-Fi 打开 (HTTPS): https://{lan_ip}:{https_port}")
        print("  (首次在手机浏览器打开时，选择「高级 -> 继续访问」以启用麦克风/摄像头)")
    print(f"  局域网 HTTP (仅预览界面):  http://{lan_ip}:{http_port}")
    print("=" * 60, flush=True)

    stop_event = asyncio.Event()
    try:
        await stop_event.wait()
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    finally:
        await runner.cleanup()


if __name__ == "__main__":
    asyncio.run(serve())
