"""Dual-platform phone control bridge (Android ADB + iOS Shortcuts/URL Schemes)
with tiered safety confirmation and Live AI tool definitions."""
from __future__ import annotations

import asyncio
import base64
import json
import os
import re
import shutil
import time
import urllib.parse
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Awaitable, Callable, Dict, List, Optional, Tuple


# Common Android package & iOS URL scheme catalog (Chinese + global apps)
APP_CATALOG: Dict[str, Dict[str, str]] = {
    "微信": {"android": "com.tencent.mm", "ios": "weixin://"},
    "wechat": {"android": "com.tencent.mm", "ios": "weixin://"},
    "支付宝": {"android": "com.eg.android.AlipayGphone", "ios": "alipays://"},
    "alipay": {"android": "com.eg.android.AlipayGphone", "ios": "alipays://"},
    "抖音": {"android": "com.ss.android.ugc.aweme", "ios": "snssdk1128://"},
    "douyin": {"android": "com.ss.android.ugc.aweme", "ios": "snssdk1128://"},
    "小红书": {"android": "com.xingin.xhs", "ios": "xhsdiscover://"},
    "xiaohongshu": {"android": "com.xingin.xhs", "ios": "xhsdiscover://"},
    "淘宝": {"android": "com.taobao.taobao", "ios": "taobao://"},
    "京东": {"android": "com.jingdong.app.mall", "ios": "openApp.jdMobile://"},
    "美团": {"android": "com.sankuai.meituan", "ios": "imeituan://"},
    "高德地图": {"android": "com.autonavi.minimap", "ios": "iosamap://"},
    "高德": {"android": "com.autonavi.minimap", "ios": "iosamap://"},
    "百度地图": {"android": "com.baidu.BaiduMap", "ios": "baidumap://"},
    "苹果地图": {"android": "com.google.android.apps.maps", "ios": "maps://"},
    "地图": {"android": "com.autonavi.minimap", "ios": "maps://"},
    "哔哩哔哩": {"android": "tv.danmaku.bili", "ios": "bilibili://"},
    "b站": {"android": "tv.danmaku.bili", "ios": "bilibili://"},
    "bilibili": {"android": "tv.danmaku.bili", "ios": "bilibili://"},
    "网易云音乐": {"android": "com.netease.cloudmusic", "ios": "orpheus://"},
    "qq音乐": {"android": "com.tencent.qqmusic", "ios": "qqmusic://"},
    "qq": {"android": "com.tencent.mobileqq", "ios": "mqq://"},
    "微博": {"android": "com.sina.weibo", "ios": "sinaweibo://"},
    "设置": {"android": "com.android.settings", "ios": "App-Prefs://"},
    "settings": {"android": "com.android.settings", "ios": "App-Prefs://"},
    "相机": {"android": "com.android.camera", "ios": "camera://"},
    "浏览器": {"android": "com.android.chrome", "ios": "https://www.google.com"},
    "chrome": {"android": "com.android.chrome", "ios": "googlechrome://"},
    "safari": {"android": "com.android.chrome", "ios": "https://www.apple.com"},
    "备忘录": {"android": "com.miui.notes", "ios": "mobilenotes://"},
    "快捷指令": {"android": "com.android.settings", "ios": "shortcuts://"},
    "shortcuts": {"android": "com.android.settings", "ios": "shortcuts://"},
    "电话": {"android": "com.android.dialer", "ios": "tel://"},
    "短信": {"android": "com.android.mms", "ios": "sms://"},
    "日历": {"android": "com.android.calendar", "ios": "calshow://"},
    "youtube": {"android": "com.google.android.youtube", "ios": "youtube://"},
    "spotify": {"android": "com.spotify.music", "ios": "spotify://"},
}

ANDROID_KEYCODES: Dict[str, int] = {
    "home": 3,
    "back": 4,
    "call": 5,
    "endcall": 6,
    "volume_up": 24,
    "volume_down": 25,
    "power": 26,
    "camera": 27,
    "enter": 66,
    "delete": 67,
    "media_play_pause": 85,
    "media_next": 87,
    "media_prev": 88,
    "mute": 164,
    "recents": 187,
    "wakeup": 224,
    "sleep": 223,
}

# Risk classification for tiered confirmation
LOW_RISK_TOOLS = {
    "phone_status",
    "phone_get_screen",
    "phone_swipe",
    "phone_copy_text",
}

SENSITIVE_TOOLS = {
    "phone_tap",
    "phone_input_text",
    "phone_open_app",
    "phone_open_url",
    "phone_run_shortcut",
}


def find_adb_binary() -> Optional[str]:
    """Locate adb on macOS/Linux (PATH, Homebrew, or Android SDK)."""
    for candidate in (
        shutil.which("adb"),
        "/opt/homebrew/bin/adb",
        "/opt/homebrew/share/android-commandlinetools/platform-tools/adb",
        "/usr/local/bin/adb",
        str(Path.home() / "Library/Android/sdk/platform-tools/adb"),
    ):
        if candidate and os.path.isfile(candidate) and os.access(candidate, os.X_OK):
            return candidate
    return None


def resolve_app_target(app_name: str) -> Tuple[str, str]:
    """Return (android_package, ios_url_scheme) for a human app name or package ID."""
    raw = (app_name or "").strip()
    low = raw.lower()
    if low in APP_CATALOG:
        entry = APP_CATALOG[low]
        return entry["android"], entry["ios"]
    # Partial match
    for k, entry in APP_CATALOG.items():
        if k in low or low in k:
            return entry["android"], entry["ios"]
    # Looks like a raw Android package ID or URL scheme
    if "." in raw and " " not in raw:
        return raw, ""
    if "://" in raw:
        return "", raw
    return raw, ""


def is_action_sensitive(tool_name: str, args: Dict[str, Any]) -> bool:
    if tool_name in SENSITIVE_TOOLS:
        return True
    if tool_name == "phone_key":
        key = str(args.get("key") or "").lower()
        return key in ("power", "sleep", "endcall", "call")
    return tool_name not in LOW_RISK_TOOLS


def summarize_tool_action(tool_name: str, args: Dict[str, Any]) -> str:
    if tool_name == "phone_status":
        return "查询手机连接状态与电量"
    if tool_name == "phone_get_screen":
        return "读取当前手机屏幕画面与按钮"
    if tool_name == "phone_tap":
        if "rx" in args and "ry" in args:
            return f"点击手机屏幕位置 ({float(args['rx']):.0%}, {float(args['ry']):.0%})"
        return f"点击手机坐标 ({args.get('x')}, {args.get('y')})"
    if tool_name == "phone_swipe":
        return f"滑动手机屏幕：{args.get('direction', 'up')}"
    if tool_name == "phone_key":
        return f"按下手机系统键：{args.get('key', 'back')}"
    if tool_name == "phone_input_text":
        txt = str(args.get("text") or "")
        return f"在手机输入文字：「{txt[:36]}」"
    if tool_name == "phone_open_app":
        return f"打开手机应用：{args.get('app_name', '')}"
    if tool_name == "phone_open_url":
        return f"在手机打开链接：{str(args.get('url', ''))[:60]}"
    if tool_name == "phone_run_shortcut":
        name = args.get("shortcut_name", "")
        inp = args.get("input_text", "")
        return f"运行 iOS 快捷指令：「{name}」" + (f"（参数：{inp[:24]}）" if inp else "")
    if tool_name == "phone_copy_text":
        return f"复制文字到手机剪贴板：「{str(args.get('text', ''))[:32]}」"
    return f"执行手机操作：{tool_name}"


# Canonical tool catalog (translated cleanly to MOSS-Live, Gemini Live, OpenAI/Qwen Realtime)
CANONICAL_PHONE_TOOLS: List[Dict[str, Any]] = [
    {
        "name": "phone_status",
        "description": "获取已连接手机的平台模式（Android ADB 或 iPhone 快捷指令模式）、设备型号、屏幕分辨率与电量信息。",
        "parameters": {"type": "object", "properties": {}, "required": []},
        "moss_execution_mode": "sync",
        "read_only": True,
    },
    {
        "name": "phone_get_screen",
        "description": "截取当前已连接 Android 手机的屏幕画面并读取可见按钮文本与归一化坐标，帮助模型看懂手机当前界面。仅在需要查看手机内容时调用。",
        "parameters": {
            "type": "object",
            "properties": {
                "include_ui_tree": {
                    "type": "boolean",
                    "description": "是否同时提取屏幕可点击控件列表与位置，默认 true。",
                }
            },
            "required": [],
        },
        "moss_execution_mode": "async_query",
        "read_only": True,
    },
    {
        "name": "phone_tap",
        "description": "点击已连接 Android 手机屏幕的指定位置。优先传归一化比例坐标 rx/ry（0.0 到 1.0，左上角为 0,0，右下角为 1,1）。",
        "parameters": {
            "type": "object",
            "properties": {
                "rx": {"type": "number", "description": "水平比例位置 0.0~1.0"},
                "ry": {"type": "number", "description": "垂直比例位置 0.0~1.0"},
                "x": {"type": "integer", "description": "可选绝对像素 X"},
                "y": {"type": "integer", "description": "可选绝对像素 Y"},
            },
            "required": [],
        },
        "moss_execution_mode": "async_effect",
        "read_only": False,
    },
    {
        "name": "phone_swipe",
        "description": "在 Android 手机屏幕上滑动页面（如向上翻页、下拉刷新、左右切换）。",
        "parameters": {
            "type": "object",
            "properties": {
                "direction": {
                    "type": "string",
                    "enum": ["up", "down", "left", "right"],
                    "description": "手指滑动方向：up 向上滑（看下方内容），down 向下滑（返回顶部/下拉刷新），left 左滑，right 右滑。",
                },
                "distance_ratio": {
                    "type": "number",
                    "description": "滑动距离占屏幕比例，默认 0.45，范围 0.1~0.85。",
                },
            },
            "required": ["direction"],
        },
        "moss_execution_mode": "sync",
        "read_only": False,
    },
    {
        "name": "phone_key",
        "description": "按下 Android 手机系统按键，如返回(back)、主屏幕(home)、多任务(recents)、音量加减(volume_up/volume_down)、播放暂停(media_play_pause)、回车(enter)。",
        "parameters": {
            "type": "object",
            "properties": {
                "key": {
                    "type": "string",
                    "enum": ["back", "home", "recents", "volume_up", "volume_down", "media_play_pause", "media_next", "enter", "power"],
                    "description": "系统按键名。",
                }
            },
            "required": ["key"],
        },
        "moss_execution_mode": "sync",
        "read_only": False,
    },
    {
        "name": "phone_input_text",
        "description": "在当前聚焦的手机输入框中输入文字（Android ADB 模式下直接输入，iOS 模式下复制到剪贴板供粘贴）。",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "要输入的文本内容。"},
                "press_enter": {"type": "boolean", "description": "输入后是否按回车/搜索，默认 false。"},
            },
            "required": ["text"],
        },
        "moss_execution_mode": "async_effect",
        "read_only": False,
    },
    {
        "name": "phone_open_app",
        "description": "在手机上打开指定 App（同时支持 Android 与 iPhone），例如微信、支付宝、高德地图、小红书、抖音、淘宝、哔哩哔哩、设置、备忘录、网易云音乐等。",
        "parameters": {
            "type": "object",
            "properties": {
                "app_name": {"type": "string", "description": "应用名称（如 微信、高德地图、设置）或包名/URL Scheme。"}
            },
            "required": ["app_name"],
        },
        "moss_execution_mode": "async_effect",
        "read_only": False,
    },
    {
        "name": "phone_open_url",
        "description": "在手机上打开网页链接或系统 Deep Link（同时支持 iPhone 与 Android），例如 https://...、tel:10086、sms:、maps://?q=咖啡厅。",
        "parameters": {
            "type": "object",
            "properties": {
                "url": {"type": "string", "description": "目标 URL 或系统 Deep Link。"}
            },
            "required": ["url"],
        },
        "moss_execution_mode": "async_effect",
        "read_only": False,
    },
    {
        "name": "phone_run_shortcut",
        "description": "在 iPhone 上运行 Apple 快捷指令（Shortcuts），可执行设闹钟、导航回家、控制智能家居、发消息、记录备忘等系统自动化任务。",
        "parameters": {
            "type": "object",
            "properties": {
                "shortcut_name": {"type": "string", "description": "iPhone「快捷指令」App 中已创建的快捷指令名称。"},
                "input_text": {"type": "string", "description": "可选，传给该快捷指令的文本参数。"},
            },
            "required": ["shortcut_name"],
        },
        "moss_execution_mode": "async_effect",
        "read_only": False,
    },
    {
        "name": "phone_copy_text",
        "description": "将文本直接写入手机剪贴板（支持 iPhone 和 Android），方便用户粘贴发送。",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "要复制到手机剪贴板的文本。"}
            },
            "required": ["text"],
        },
        "moss_execution_mode": "sync",
        "read_only": False,
    },
]


def get_moss_tools() -> List[Dict[str, Any]]:
    out = []
    for t in CANONICAL_PHONE_TOOLS:
        out.append({
            "type": "function",
            "name": t["name"],
            "description": t["description"],
            "parameters": t["parameters"],
            "execution_mode": t["moss_execution_mode"],
            "read_only": t["read_only"],
        })
    return out


def get_openai_tools() -> List[Dict[str, Any]]:
    out = []
    for t in CANONICAL_PHONE_TOOLS:
        out.append({
            "type": "function",
            "name": t["name"],
            "description": t["description"],
            "parameters": t["parameters"],
        })
    return out


def get_gemini_tools() -> List[Dict[str, Any]]:
    decls = []
    for t in CANONICAL_PHONE_TOOLS:
        decls.append({
            "name": t["name"],
            "description": t["description"],
            "parameters": t["parameters"],
        })
    return [{"functionDeclarations": decls}]


class AndroidAdbDriver:
    """Async ADB bridge for real Android phone control & screen capture."""

    def __init__(self, adb_path: Optional[str] = None) -> None:
        self._adb_path = adb_path

    @property
    def adb_path(self) -> Optional[str]:
        if self._adb_path and os.path.isfile(self._adb_path):
            return self._adb_path
        self._adb_path = find_adb_binary()
        return self._adb_path

    async def _run(self, *args: str, serial: Optional[str] = None, timeout: float = 8.0) -> Tuple[int, bytes, bytes]:
        adb = self.adb_path
        if not adb:
            raise RuntimeError("本机未检测到 adb 工具（可执行 brew install --cask android-platform-tools 安装）")
        cmd = [adb]
        if serial:
            cmd.extend(["-s", serial])
        cmd.extend(args)
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
            return proc.returncode or 0, stdout, stderr
        except asyncio.TimeoutError:
            proc.kill()
            await proc.communicate()
            raise TimeoutError(f"ADB 命令超时: {' '.join(args)}")

    async def list_devices(self) -> List[Dict[str, str]]:
        if not self.adb_path:
            return []
        rc, out, _ = await self._run("devices", "-l", timeout=4.0)
        if rc != 0:
            return []
        devices: List[Dict[str, str]] = []
        for line in out.decode("utf-8", errors="ignore").splitlines()[1:]:
            line = line.strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) < 2:
                continue
            serial, state = parts[0], parts[1]
            model = ""
            for p in parts[2:]:
                if p.startswith("model:"):
                    model = p.split(":", 1)[1]
            devices.append({"serial": serial, "state": state, "model": model or serial})
        return devices

    async def get_primary_serial(self) -> Optional[str]:
        devices = await self.list_devices()
        for d in devices:
            if d["state"] == "device":
                return d["serial"]
        return None

    async def connect_wireless(self, address: str) -> Dict[str, Any]:
        addr = address.strip()
        if not addr:
            return {"ok": False, "message": "请提供无线调试地址（如 192.168.x.x:5555）"}
        rc, out, err = await self._run("connect", addr, timeout=8.0)
        text = (out + err).decode("utf-8", errors="ignore").strip()
        ok = rc == 0 and ("connected" in text.lower() or "already connected" in text.lower())
        return {"ok": ok, "message": text}

    async def pair_wireless(self, address: str, code: str) -> Dict[str, Any]:
        rc, out, err = await self._run("pair", address.strip(), code.strip(), timeout=10.0)
        text = (out + err).decode("utf-8", errors="ignore").strip()
        ok = rc == 0 and "successfully paired" in text.lower()
        return {"ok": ok, "message": text}

    async def get_screen_size(self, serial: str) -> Tuple[int, int]:
        rc, out, _ = await self._run("shell", "wm", "size", serial=serial, timeout=4.0)
        txt = out.decode("utf-8", errors="ignore")
        m = re.search(r"Override size:\s*(\d+)x(\d+)", txt) or re.search(r"Physical size:\s*(\d+)x(\d+)", txt)
        if m:
            return int(m.group(1)), int(m.group(2))
        return 1080, 2400

    async def get_device_info(self, serial: str) -> Dict[str, Any]:
        w, h = await self.get_screen_size(serial)
        _, model_b, _ = await self._run("shell", "getprop", "ro.product.model", serial=serial, timeout=3.0)
        _, ver_b, _ = await self._run("shell", "getprop", "ro.build.version.release", serial=serial, timeout=3.0)
        _, bat_b, _ = await self._run("shell", "dumpsys", "battery", serial=serial, timeout=3.0)
        bat_m = re.search(r"level:\s*(\d+)", bat_b.decode("utf-8", errors="ignore"))
        return {
            "serial": serial,
            "model": model_b.decode("utf-8", errors="ignore").strip() or serial,
            "android_version": ver_b.decode("utf-8", errors="ignore").strip(),
            "width": w,
            "height": h,
            "battery": int(bat_m.group(1)) if bat_m else None,
        }

    async def capture_screen_png(self, serial: str) -> bytes:
        rc, out, err = await self._run("exec-out", "screencap", "-p", serial=serial, timeout=6.0)
        if rc != 0 or not out:
            raise RuntimeError(f"截屏失败: {err.decode('utf-8', errors='ignore')}")
        return out

    async def dump_ui_elements(self, serial: str, width: int, height: int, max_items: int = 35) -> List[Dict[str, Any]]:
        try:
            await self._run("shell", "uiautomator", "dump", "/sdcard/omnilive_ui.xml", serial=serial, timeout=5.0)
            rc, out, _ = await self._run("exec-out", "cat", "/sdcard/omnilive_ui.xml", serial=serial, timeout=4.0)
            if rc != 0 or not out:
                return []
            root = ET.fromstring(out.decode("utf-8", errors="ignore"))
        except Exception:
            return []

        items: List[Dict[str, Any]] = []
        bounds_re = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
        for node in root.iter("node"):
            text = (node.attrib.get("text") or "").strip()
            desc = (node.attrib.get("content-desc") or "").strip()
            clickable = node.attrib.get("clickable") == "true"
            label = text or desc
            if not label and not clickable:
                continue
            m = bounds_re.match(node.attrib.get("bounds") or "")
            if not m:
                continue
            x1, y1, x2, y2 = map(int, m.groups())
            cx = (x1 + x2) / 2.0
            cy = (y1 + y2) / 2.0
            if label:
                items.append({
                    "label": label[:40],
                    "clickable": clickable,
                    "rx": round(cx / max(1, width), 3),
                    "ry": round(cy / max(1, height), 3),
                })
            if len(items) >= max_items:
                break
        return items

    async def tap(self, serial: str, x: int, y: int) -> None:
        rc, _, err = await self._run("shell", "input", "tap", str(int(x)), str(int(y)), serial=serial)
        if rc != 0:
            raise RuntimeError(err.decode("utf-8", errors="ignore"))

    async def swipe(self, serial: str, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 280) -> None:
        rc, _, err = await self._run(
            "shell", "input", "swipe",
            str(int(x1)), str(int(y1)), str(int(x2)), str(int(y2)), str(int(duration_ms)),
            serial=serial,
        )
        if rc != 0:
            raise RuntimeError(err.decode("utf-8", errors="ignore"))

    async def keyevent(self, serial: str, keycode: int) -> None:
        rc, _, err = await self._run("shell", "input", "keyevent", str(int(keycode)), serial=serial)
        if rc != 0:
            raise RuntimeError(err.decode("utf-8", errors="ignore"))

    async def input_text(self, serial: str, text: str, press_enter: bool = False) -> Dict[str, Any]:
        clean = text.strip()
        if not clean:
            return {"ok": False, "message": "输入内容为空"}
        is_ascii = all(32 <= ord(ch) < 127 for ch in clean)
        if is_ascii:
            escaped = clean.replace(" ", "%s").replace("&", "\\&").replace("'", "\\'")
            rc, _, err = await self._run("shell", "input", "text", escaped, serial=serial)
            if rc != 0:
                raise RuntimeError(err.decode("utf-8", errors="ignore"))
            if press_enter:
                await self.keyevent(serial, ANDROID_KEYCODES["enter"])
            return {"ok": True, "method": "adb_input_text", "text": clean}
        # Non-ASCII (e.g. Chinese): set Android clipboard via cmd clipboard (Android 10+) and send paste key (279)
        await self._run("shell", "cmd", "clipboard", "set", "text", clean, serial=serial, timeout=4.0)
        await self.keyevent(serial, 279)  # KEYCODE_PASTE
        if press_enter:
            await self.keyevent(serial, ANDROID_KEYCODES["enter"])
        return {"ok": True, "method": "adb_clipboard_paste", "text": clean}

    async def open_app(self, serial: str, package: str) -> Dict[str, Any]:
        rc, out, err = await self._run(
            "shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1",
            serial=serial, timeout=6.0,
        )
        msg = (out + err).decode("utf-8", errors="ignore").strip()
        if rc != 0 or "No activities found" in msg:
            return {"ok": False, "package": package, "message": f"无法打开 {package}: {msg[:160]}"}
        return {"ok": True, "package": package}

    async def open_url(self, serial: str, url: str) -> Dict[str, Any]:
        rc, out, err = await self._run(
            "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", url,
            serial=serial, timeout=6.0,
        )
        msg = (out + err).decode("utf-8", errors="ignore").strip()
        return {"ok": rc == 0, "url": url, "message": msg[:160]}


class PhoneController:
    """Session-aware dual-platform phone control coordinator with tiered safety confirmations."""

    def __init__(self, adb_driver: Optional[AndroidAdbDriver] = None) -> None:
        self.adb = adb_driver or AndroidAdbDriver()
        self.enabled: bool = True
        self.mode: str = "auto"  # auto | android_adb | ios_shortcuts
        self.safety_mode: str = "tiered"  # tiered | confirm_all | auto_all
        self._pending_confirmations: Dict[str, asyncio.Future] = {}
        self._action_history: List[Dict[str, Any]] = []

    def configure(
        self,
        *,
        enabled: Optional[bool] = None,
        mode: Optional[str] = None,
        safety_mode: Optional[str] = None,
    ) -> Dict[str, Any]:
        if enabled is not None:
            self.enabled = bool(enabled)
        if mode in ("auto", "android_adb", "ios_shortcuts"):
            self.mode = mode
        if safety_mode in ("tiered", "confirm_all", "auto_all"):
            self.safety_mode = safety_mode
        return self.get_settings()

    def get_settings(self) -> Dict[str, Any]:
        return {
            "enabled": self.enabled,
            "mode": self.mode,
            "safety_mode": self.safety_mode,
        }

    def emergency_stop(self) -> None:
        self.enabled = False
        for req_id, fut in list(self._pending_confirmations.items()):
            if not fut.done():
                fut.set_result({"approved": False, "reason": "emergency_stop"})
        self._pending_confirmations.clear()

    def resolve_confirmation(self, request_id: str, approved: bool, client_result: Optional[Dict[str, Any]] = None) -> bool:
        fut = self._pending_confirmations.pop(request_id, None)
        if fut and not fut.done():
            fut.set_result({"approved": bool(approved), "client_result": client_result})
            return True
        return False

    async def get_full_status(self) -> Dict[str, Any]:
        adb_installed = self.adb.adb_path is not None
        devices = await self.adb.list_devices() if adb_installed else []
        primary = next((d for d in devices if d["state"] == "device"), None)
        device_info = None
        if primary:
            try:
                device_info = await self.adb.get_device_info(primary["serial"])
            except Exception:
                device_info = primary

        effective_driver = (
            "android_adb"
            if (self.mode == "android_adb" or (self.mode == "auto" and primary is not None))
            else "ios_shortcuts"
        )
        return {
            **self.get_settings(),
            "adb_installed": adb_installed,
            "adb_path": self.adb.adb_path,
            "android_devices": devices,
            "active_android": device_info,
            "effective_driver": effective_driver,
            "recent_actions": self._action_history[-15:],
        }

    def _record_action(self, tool_name: str, summary: str, status: str, driver: str, detail: str = "") -> Dict[str, Any]:
        rec = {
            "id": uuid.uuid4().hex[:8],
            "tool": tool_name,
            "summary": summary,
            "status": status,
            "driver": driver,
            "detail": detail[:180],
            "ts": int(time.time() * 1000),
        }
        self._action_history.append(rec)
        if len(self._action_history) > 50:
            self._action_history = self._action_history[-50:]
        return rec

    def _build_ios_client_action(self, tool_name: str, args: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        if tool_name == "phone_open_app":
            app_name = str(args.get("app_name") or "").strip()
            _, scheme = resolve_app_target(app_name)
            if scheme:
                return {"kind": "open_url", "url": scheme, "label": f"打开 {app_name}"}
            return None
        if tool_name == "phone_open_url":
            url = str(args.get("url") or "").strip()
            if url:
                return {"kind": "open_url", "url": url, "label": f"打开链接"}
            return None
        if tool_name == "phone_run_shortcut":
            name = str(args.get("shortcut_name") or "").strip()
            inp = str(args.get("input_text") or "").strip()
            q = {"name": name}
            if inp:
                q["input"] = "text"
                q["text"] = inp
            url = f"shortcuts://run-shortcut?{urllib.parse.urlencode(q, quote_via=urllib.parse.quote)}"
            return {"kind": "open_url", "url": url, "label": f"运行快捷指令「{name}」"}
        if tool_name in ("phone_copy_text", "phone_input_text"):
            text = str(args.get("text") or "")
            return {"kind": "copy_text", "text": text, "label": "复制到剪贴板"}
        return None

    async def execute_tool(
        self,
        tool_name: str,
        args: Dict[str, Any],
        emit_json: Callable[[Dict[str, Any]], Awaitable[None]],
    ) -> Dict[str, Any]:
        """Execute a Live AI phone control tool with safety confirmation and dual-platform routing."""
        summary = summarize_tool_action(tool_name, args)

        if not self.enabled and tool_name != "phone_status":
            rec = self._record_action(tool_name, summary, "blocked", "none", "手机操控开关已关闭")
            await emit_json({"type": "phone.action_log", "action": rec})
            return {"ok": False, "error": "phone_control_disabled", "message": "用户已关闭「AI 操控手机」开关，请先提醒用户开启后再操作。"}

        # Determine active driver
        serial = await self.adb.get_primary_serial() if self.mode in ("auto", "android_adb") else None
        use_android = (self.mode == "android_adb") or (self.mode == "auto" and serial is not None)
        driver = "android_adb" if use_android else "ios_shortcuts"

        if tool_name == "phone_status":
            st = await self.get_full_status()
            rec = self._record_action(tool_name, summary, "done", driver)
            await emit_json({"type": "phone.action_log", "action": rec})
            return {
                "ok": True,
                "driver": driver,
                "safety_mode": self.safety_mode,
                "android_connected": st["active_android"] is not None,
                "android_device": st["active_android"],
                "ios_shortcuts_ready": True,
            }

        # Pre-compute client_action (for iOS/PWA execution inside user tap gesture!)
        ios_client_action = None if use_android else self._build_ios_client_action(tool_name, args)

        # Tiered confirmation gate
        need_confirm = False
        if self.safety_mode == "confirm_all":
            need_confirm = True
        elif self.safety_mode == "tiered":
            need_confirm = is_action_sensitive(tool_name, args)
        # In iOS mode, URL scheme / Shortcuts launch benefits from user tap inside the confirmation modal
        if not use_android and ios_client_action and ios_client_action.get("kind") == "open_url" and self.safety_mode != "auto_all":
            need_confirm = True

        if need_confirm:
            req_id = uuid.uuid4().hex[:10]
            loop = asyncio.get_running_loop()
            fut: asyncio.Future = loop.create_future()
            self._pending_confirmations[req_id] = fut
            await emit_json({
                "type": "phone.confirm_request",
                "request_id": req_id,
                "tool": tool_name,
                "summary": summary,
                "args": args,
                "driver": driver,
                "client_action": ios_client_action,
                "timeout_s": 25,
            })
            try:
                decision = await asyncio.wait_for(fut, timeout=26.0)
            except asyncio.TimeoutError:
                self._pending_confirmations.pop(req_id, None)
                rec = self._record_action(tool_name, summary, "timeout", driver, "等待用户确认超时")
                await emit_json({"type": "phone.action_log", "action": rec})
                return {"ok": False, "error": "confirmation_timeout", "message": "用户 25 秒内未确认，已取消该手机操作。"}

            if not decision.get("approved"):
                rec = self._record_action(tool_name, summary, "denied", driver, "用户拒绝执行")
                await emit_json({"type": "phone.action_log", "action": rec})
                return {"ok": False, "error": "user_denied", "message": "用户拒绝了本次手机操控请求。"}

            # If iOS client already launched URL/Shortcut inside the confirm tap gesture, we're done!
            if not use_android and ios_client_action is not None:
                rec = self._record_action(tool_name, summary, "done", "ios_shortcuts", ios_client_action.get("label", ""))
                await emit_json({"type": "phone.action_log", "action": rec})
                return {
                    "ok": True,
                    "driver": "ios_shortcuts",
                    "executed_on_client": True,
                    "action": ios_client_action,
                    "message": f"已在手机端触发：{summary}",
                }

        # Execute on Android ADB or dispatch auto client_action for iOS
        if use_android:
            if not serial:
                rec = self._record_action(tool_name, summary, "error", "android_adb", "未检测到已授权的 Android ADB 设备")
                await emit_json({"type": "phone.action_log", "action": rec})
                return {
                    "ok": False,
                    "driver": "android_adb",
                    "error": "no_android_device",
                    "message": "当前未检测到连接的 Android 手机（请确认已安装 adb 并开启 USB/无线调试，或切换为 iPhone 快捷指令模式）。",
                }
            try:
                result = await self._execute_android(serial, tool_name, args)
                rec = self._record_action(tool_name, summary, "done" if result.get("ok") else "error", "android_adb", str(result.get("message") or ""))
                await emit_json({"type": "phone.action_log", "action": rec})
                return result
            except Exception as exc:
                rec = self._record_action(tool_name, summary, "error", "android_adb", str(exc))
                await emit_json({"type": "phone.action_log", "action": rec})
                return {"ok": False, "driver": "android_adb", "error": "adb_error", "message": str(exc)}

        # iOS / PWA client-side execution path
        if ios_client_action is not None:
            await emit_json({"type": "phone.client_action", "tool": tool_name, "summary": summary, "action": ios_client_action})
            rec = self._record_action(tool_name, summary, "done", "ios_shortcuts", ios_client_action.get("label", ""))
            await emit_json({"type": "phone.action_log", "action": rec})
            return {
                "ok": True,
                "driver": "ios_shortcuts",
                "action": ios_client_action,
                "message": f"已向手机端下发操作：{summary}",
            }

        # Unsupported low-level touch/key on iOS sandbox -> return honest guidance
        msg = (
            "当前处于 iPhone/浏览器模式，iOS 系统沙箱不支持跨 App 模拟点击、滑动或系统按键。"
            "请改用 phone_open_app、phone_open_url、phone_run_shortcut 或 phone_copy_text，"
            "或通过语音引导用户自行操作；若要完整触控，请使用 Android 手机开启 ADB 调试连接本机。"
        )
        rec = self._record_action(tool_name, summary, "unsupported", "ios_shortcuts", "iOS 沙箱限制")
        await emit_json({"type": "phone.action_log", "action": rec})
        return {"ok": False, "driver": "ios_shortcuts", "error": "ios_sandbox_limitation", "message": msg}

    async def _execute_android(self, serial: str, tool_name: str, args: Dict[str, Any]) -> Dict[str, Any]:
        if tool_name == "phone_get_screen":
            w, h = await self.adb.get_screen_size(serial)
            png = await self.adb.capture_screen_png(serial)
            include_ui = args.get("include_ui_tree", True)
            elements = await self.adb.dump_ui_elements(serial, w, h) if include_ui else []
            data_url = "data:image/png;base64," + base64.b64encode(png).decode("ascii")
            return {
                "ok": True,
                "driver": "android_adb",
                "screen_size": {"width": w, "height": h},
                "ui_elements": elements,
                "screenshot_data_url": data_url,
                "message": f"已截取手机画面 ({w}x{h})，识别到 {len(elements)} 个界面文本/按钮。",
            }

        if tool_name == "phone_tap":
            w, h = await self.adb.get_screen_size(serial)
            if "rx" in args and "ry" in args and args["rx"] is not None and args["ry"] is not None:
                x = int(max(0.0, min(1.0, float(args["rx"]))) * w)
                y = int(max(0.0, min(1.0, float(args["ry"]))) * h)
            else:
                x = int(args.get("x") or w // 2)
                y = int(args.get("y") or h // 2)
            await self.adb.tap(serial, x, y)
            return {"ok": True, "driver": "android_adb", "x": x, "y": y, "message": f"已点击坐标 ({x}, {y})"}

        if tool_name == "phone_swipe":
            w, h = await self.adb.get_screen_size(serial)
            direction = str(args.get("direction") or "up").lower()
            dist = max(0.1, min(0.85, float(args.get("distance_ratio") or 0.45)))
            cx, cy = w // 2, h // 2
            dx, dy = int(w * dist / 2), int(h * dist / 2)
            coords = {
                "up": (cx, cy + dy, cx, cy - dy),
                "down": (cx, cy - dy, cx, cy + dy),
                "left": (cx + dx, cy, cx - dx, cy),
                "right": (cx - dx, cy, cx + dx, cy),
            }.get(direction, (cx, cy + dy, cx, cy - dy))
            await self.adb.swipe(serial, *coords)
            return {"ok": True, "driver": "android_adb", "direction": direction, "message": f"已向 {direction} 滑动屏幕"}

        if tool_name == "phone_key":
            key = str(args.get("key") or "back").lower()
            kc = ANDROID_KEYCODES.get(key)
            if kc is None:
                return {"ok": False, "message": f"不支持的按键: {key}"}
            await self.adb.keyevent(serial, kc)
            return {"ok": True, "driver": "android_adb", "key": key, "message": f"已按下 {key} 键"}

        if tool_name == "phone_input_text":
            return await self.adb.input_text(serial, str(args.get("text") or ""), bool(args.get("press_enter", False)))

        if tool_name == "phone_open_app":
            app_name = str(args.get("app_name") or "").strip()
            pkg, _ = resolve_app_target(app_name)
            return await self.adb.open_app(serial, pkg)

        if tool_name == "phone_open_url":
            return await self.adb.open_url(serial, str(args.get("url") or "").strip())

        if tool_name == "phone_copy_text":
            txt = str(args.get("text") or "")
            await self.adb._run("shell", "cmd", "clipboard", "set", "text", txt, serial=serial, timeout=4.0)
            return {"ok": True, "driver": "android_adb", "message": "已复制到手机剪贴板"}

        if tool_name == "phone_run_shortcut":
            return {"ok": False, "driver": "android_adb", "message": "当前连接的是 Android 手机，不支持 Apple 快捷指令；请改用 phone_open_app 或 phone_tap。"}

        return {"ok": False, "message": f"未知工具: {tool_name}"}
