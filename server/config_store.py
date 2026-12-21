"""Local configuration loader and persistent store for all Live model providers."""
from __future__ import annotations

import copy
import json
import os
from pathlib import Path
from typing import Any, Dict, List
from urllib.parse import urlparse


PROJECT_ROOT = Path(__file__).resolve().parent.parent
ENV_LOCAL_PATH = PROJECT_ROOT / ".env.local"
LOCAL_CONFIG_PATH = PROJECT_ROOT / "data" / "providers.local.json"


def _parse_env_file(path: Path) -> Dict[str, str]:
    values: Dict[str, str] = {}
    if not path.exists():
        return values
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        k = k.strip()
        v = v.strip().strip('"').strip("'")
        values[k] = v
    return values


def resolve_moss_endpoints(url_value: str) -> Dict[str, str]:
    """Normalize user-entered MOSS URL (e.g. https://platform.moss.cn/) into
    official REST and WebSocket endpoints while preserving custom overrides."""
    raw = (url_value or "").strip() or "https://platform.moss.cn/"
    parsed = urlparse(raw if "://" in raw else f"https://{raw}")
    host = (parsed.hostname or "").lower()

    # Official MOSS portal -> official API host api.mosi.cn
    if host in ("platform.moss.cn", "www.moss.cn", "moss.cn", "api.mosi.cn", ""):
        return {
            "platform_url": "https://platform.moss.cn/",
            "api_base_url": "https://api.mosi.cn",
            "ws_url": "wss://api.mosi.cn/v1/realtime",
        }

    # Custom relay or enterprise private deployment
    if parsed.scheme in ("ws", "wss"):
        ws_url = raw.rstrip("/")
        http_scheme = "https" if parsed.scheme == "wss" else "http"
        api_base = f"{http_scheme}://{parsed.netloc}"
        return {
            "platform_url": raw,
            "api_base_url": api_base,
            "ws_url": ws_url,
        }

    api_base = f"{parsed.scheme}://{parsed.netloc}"
    ws_scheme = "wss" if parsed.scheme == "https" else "ws"
    ws_path = parsed.path.rstrip("/")
    ws_url = f"{ws_scheme}://{parsed.netloc}{ws_path if ws_path else '/v1/realtime'}"
    return {
        "platform_url": raw,
        "api_base_url": api_base,
        "ws_url": ws_url,
    }


def mask_secret(secret: str) -> str:
    if not secret:
        return ""
    if len(secret) <= 10:
        return "*" * len(secret)
    return f"{secret[:6]}••••{secret[-4:]}"


PROVIDER_CATALOG: List[Dict[str, Any]] = [
    {
        "id": "moss_live",
        "name": "MOSS-Live",
        "vendor": "模思智能 / OpenMOSS",
        "badge": "已预配置",
        "color": "#38bdf8",
        "description": "全双工实时音视频对话，支持边听边说、语义打断、VP8/H.264实时视觉流、动态音色与同声传译。",
        "capabilities": {
            "audio": True,
            "video_stream": True,
            "screen_share": True,
            "video_snapshot": True,
            "phone_control": True,
            "barge_in": True,
            "dynamic_voices": True,
            "text_input": True,
        },
        "models": [
            {"id": "moss-live-1.1", "label": "moss-live-1.1（推荐 · 全双工音视频）"},
            {"id": "moss-live-1.1-2026-12-03", "label": "moss-live-1.1-2026-12-03（快照版）"},
            {"id": "moss-live-1.0", "label": "moss-live-1.0（兼容映射）"},
            {"id": "moss-live-1.1:interpret", "label": "MOSS 同声传译（中英双向互译）"},
        ],
        "default_voices": [
            {"id": "6c3152b1-1d4f-4e49-ade3-09f447712fec", "name": "暖暖（官方默认女声）"},
            {"id": "6cc93520-3207-4f7a-bca9-2d560b9c306b", "name": "沐沐（官方默认男声）"},
        ],
        "fields": [
            {"key": "platform_url", "label": "平台 / API URL", "type": "url", "placeholder": "https://platform.moss.cn/"},
            {"key": "api_key", "label": "API Key", "type": "password", "placeholder": "sk-..."},
            {"key": "model", "label": "模型", "type": "select"},
            {"key": "voice_id", "label": "音色", "type": "voice"},
            {"key": "reply_language", "label": "回复语言", "type": "select_static", "options": [
                {"id": "zh", "label": "中文 (zh)"},
                {"id": "auto", "label": "自动跟随 (auto)"},
                {"id": "en", "label": "English (en)"},
                {"id": "ja", "label": "日本語 (ja)"},
                {"id": "ko", "label": "한국어 (ko)"},
            ]},
            {"key": "scenario_preset", "label": "接话风格", "type": "select_static", "options": [
                {"id": "normal", "label": "日常自然 (normal)"},
                {"id": "eager", "label": "积极主动 (eager)"},
                {"id": "cautious", "label": "谨慎抗噪 (cautious)"},
            ]},
            {"key": "persona_name", "label": "助手名称", "type": "text", "placeholder": "小安"},
            {"key": "instructions", "label": "系统人设 / 指令", "type": "textarea", "placeholder": "你是自然亲切的实时语音视觉助手..."},
        ],
    },
    {
        "id": "gemini_live",
        "name": "Gemini Live",
        "vendor": "Google DeepMind",
        "badge": "多模态视觉",
        "color": "#818cf8",
        "description": "Google Gemini Multimodal Live API（BidiGenerateContent），支持原生语音、1fps 摄像头视频流与自然打断。",
        "capabilities": {
            "audio": True,
            "video_stream": True,
            "screen_share": True,
            "video_snapshot": True,
            "phone_control": True,
            "barge_in": True,
            "dynamic_voices": False,
            "text_input": True,
        },
        "models": [
            {"id": "gemini-2.5-flash-native-audio-preview-12-2025", "label": "Gemini 2.5 Flash Native Audio (推荐)"},
            {"id": "gemini-2.5-flash-native-audio-preview-09-2025", "label": "Gemini 2.5 Flash Native Audio (09-2025)"},
            {"id": "gemini-2.0-flash-live-001", "label": "Gemini 2.0 Flash Live"},
        ],
        "default_voices": [
            {"id": "Aoede", "name": "Aoede（柔和清亮）"},
            {"id": "Puck", "name": "Puck（活泼自然）"},
            {"id": "Charon", "name": "Charon（沉稳磁性）"},
            {"id": "Kore", "name": "Kore（专业清晰）"},
            {"id": "Fenrir", "name": "Fenrir（浑厚有力）"},
        ],
        "fields": [
            {"key": "api_key", "label": "Gemini API Key", "type": "password", "placeholder": "AIza..."},
            {"key": "ws_url", "label": "WebSocket Base URL（可选）", "type": "url", "placeholder": "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"},
            {"key": "model", "label": "模型", "type": "select"},
            {"key": "voice_id", "label": "音色", "type": "voice"},
            {"key": "instructions", "label": "系统指令", "type": "textarea", "placeholder": "You are a helpful, concise multimodal live assistant."},
        ],
    },
    {
        "id": "openai_realtime",
        "name": "OpenAI Realtime",
        "vendor": "OpenAI",
        "badge": "GA / Beta",
        "color": "#34d399",
        "description": "OpenAI Realtime API，兼容最新 GA（gpt-realtime）与 Beta（gpt-4o-realtime-preview）事件协议。",
        "capabilities": {
            "audio": True,
            "video_stream": False,
            "screen_share": False,
            "video_snapshot": True,
            "phone_control": True,
            "barge_in": True,
            "dynamic_voices": False,
            "text_input": True,
        },
        "models": [
            {"id": "gpt-realtime", "label": "gpt-realtime (GA 推荐)"},
            {"id": "gpt-realtime-mini", "label": "gpt-realtime-mini"},
            {"id": "gpt-4o-realtime-preview", "label": "gpt-4o-realtime-preview (Beta)"},
            {"id": "gpt-4o-mini-realtime-preview", "label": "gpt-4o-mini-realtime-preview (Beta)"},
        ],
        "default_voices": [
            {"id": "marin", "name": "Marin（自然女声 · GA）"},
            {"id": "cedar", "name": "Cedar（自然男声 · GA）"},
            {"id": "alloy", "name": "Alloy"},
            {"id": "ash", "name": "Ash"},
            {"id": "coral", "name": "Coral"},
            {"id": "sage", "name": "Sage"},
            {"id": "shimmer", "name": "Shimmer"},
            {"id": "verse", "name": "Verse"},
        ],
        "fields": [
            {"key": "api_key", "label": "OpenAI API Key", "type": "password", "placeholder": "sk-..."},
            {"key": "ws_url", "label": "WebSocket URL（可选中转）", "type": "url", "placeholder": "wss://api.openai.com/v1/realtime"},
            {"key": "model", "label": "模型", "type": "select"},
            {"key": "api_mode", "label": "协议版本", "type": "select_static", "options": [
                {"id": "ga", "label": "GA 正式版 (gpt-realtime)"},
                {"id": "beta", "label": "Beta 预览版 (OpenAI-Beta header)"},
            ]},
            {"key": "voice_id", "label": "音色", "type": "voice"},
            {"key": "instructions", "label": "系统指令", "type": "textarea", "placeholder": "请用自然简洁的中文交流。"},
        ],
    },
    {
        "id": "qwen_omni",
        "name": "通义千问 Qwen-Omni",
        "vendor": "阿里云百炼 DashScope",
        "badge": "音视频",
        "color": "#a78bfa",
        "description": "阿里云 DashScope Qwen-Omni-Realtime，支持实时语音交互与 1fps 摄像头视觉理解（input_image_buffer）。",
        "capabilities": {
            "audio": True,
            "video_stream": True,
            "screen_share": True,
            "video_snapshot": True,
            "phone_control": True,
            "barge_in": True,
            "dynamic_voices": False,
            "text_input": True,
        },
        "models": [
            {"id": "qwen-omni-turbo-realtime", "label": "qwen-omni-turbo-realtime (推荐)"},
            {"id": "qwen-omni-turbo-realtime-latest", "label": "qwen-omni-turbo-realtime-latest"},
            {"id": "qwen2.5-omni-7b", "label": "qwen2.5-omni-7b"},
        ],
        "default_voices": [
            {"id": "Chelsie", "name": "Chelsie（温柔女声）"},
            {"id": "Cherry", "name": "Cherry（清甜女声）"},
            {"id": "Ethan", "name": "Ethan（阳光男声）"},
            {"id": "Serena", "name": "Serena（知性女声）"},
        ],
        "fields": [
            {"key": "api_key", "label": "DashScope API Key", "type": "password", "placeholder": "sk-..."},
            {"key": "ws_url", "label": "WebSocket URL", "type": "url", "placeholder": "wss://dashscope.aliyuncs.com/api-ws/v1/realtime"},
            {"key": "model", "label": "模型", "type": "select"},
            {"key": "voice_id", "label": "音色", "type": "voice"},
            {"key": "instructions", "label": "系统指令", "type": "textarea", "placeholder": "你是通义实时语音视觉助手，回答简洁口语化。"},
        ],
    },
    {
        "id": "doubao_realtime",
        "name": "豆包 Realtime",
        "vendor": "火山引擎 ByteDance",
        "badge": "端到端语音",
        "color": "#fb923c",
        "description": "火山引擎豆包端到端实时语音大模型（v3 二进制帧协议），超低延迟拟人中文对话。",
        "capabilities": {
            "audio": True,
            "video_stream": False,
            "video_snapshot": False,
            "barge_in": True,
            "dynamic_voices": False,
            "text_input": True,
        },
        "models": [
            {"id": "volc.speech.dialog", "label": "豆包端到端实时语音 (volc.speech.dialog)"},
        ],
        "default_voices": [
            {"id": "zh_female_vv_jupiter_bigtts", "name": "VV（默认活泼女声）"},
            {"id": "zh_female_xiaohe_jupiter_bigtts", "name": "小禾（亲切女声）"},
            {"id": "zh_male_yunzhou_jupiter_bigtts", "name": "云舟（自然男声）"},
            {"id": "zh_male_xiaotian_jupiter_bigtts", "name": "小天（爽朗男声）"},
        ],
        "fields": [
            {"key": "api_key", "label": "X-Api-Key（或 Access Key）", "type": "password", "placeholder": "火山引擎 API Key / Access Token"},
            {"key": "app_id", "label": "X-Api-App-ID（若使用 AppID+AccessKey 模式）", "type": "text", "placeholder": "可选：你的 App ID"},
            {"key": "app_key", "label": "X-Api-App-Key（默认固定值）", "type": "text", "placeholder": "PlgvMymc7f3tQnJ6"},
            {"key": "resource_id", "label": "Resource ID", "type": "text", "placeholder": "volc.speech.dialog"},
            {"key": "ws_url", "label": "WebSocket URL", "type": "url", "placeholder": "wss://openspeech.bytedance.com/api/v3/realtime/dialogue"},
            {"key": "voice_id", "label": "音色 Speaker", "type": "voice"},
            {"key": "instructions", "label": "人设 / Bot 背景", "type": "textarea", "placeholder": "你是一个热情自然的中文实时语音助手。"},
        ],
    },
    {
        "id": "custom_realtime",
        "name": "自定义 Live 接入",
        "vendor": "OpenAI Realtime 兼容协议",
        "badge": "通用扩展",
        "color": "#f472b6",
        "description": "支持接入任意兼容 OpenAI Realtime WebSocket 协议的第三方或自托管 Live 模型（如智谱 GLM-Realtime、MiniMax、StepFun、中转网关等）。",
        "capabilities": {
            "audio": True,
            "video_stream": False,
            "screen_share": False,
            "video_snapshot": True,
            "phone_control": True,
            "barge_in": True,
            "dynamic_voices": False,
            "text_input": True,
        },
        "models": [
            {"id": "custom", "label": "自定义模型 ID（在下方填写）"},
        ],
        "default_voices": [
            {"id": "alloy", "name": "alloy"},
        ],
        "fields": [
            {"key": "ws_url", "label": "WebSocket URL", "type": "url", "placeholder": "wss://your-host/v1/realtime"},
            {"key": "api_key", "label": "API Key", "type": "password", "placeholder": "sk-..."},
            {"key": "model", "label": "模型 ID", "type": "text", "placeholder": "glm-realtime / step-1o-audio / ..."},
            {"key": "auth_mode", "label": "鉴权方式", "type": "select_static", "options": [
                {"id": "bearer", "label": "Header: Authorization: Bearer <key>"},
                {"id": "api_key_header", "label": "Header: api-key: <key>"},
                {"id": "query_key", "label": "Query: ?api_key=<key>"},
            ]},
            {"key": "api_mode", "label": "事件协议", "type": "select_static", "options": [
                {"id": "beta", "label": "标准 Beta (response.audio.delta)"},
                {"id": "ga", "label": "新版 GA (response.output_audio.delta)"},
            ]},
            {"key": "sample_rate", "label": "模型采样率 (Hz)", "type": "select_static", "options": [
                {"id": "24000", "label": "24000 Hz（OpenAI/StepFun/GLM 默认）"},
                {"id": "16000", "label": "16000 Hz"},
                {"id": "48000", "label": "48000 Hz"},
            ]},
            {"key": "voice_id", "label": "音色 ID", "type": "text", "placeholder": "alloy"},
            {"key": "instructions", "label": "系统指令", "type": "textarea", "placeholder": "你是一个实时语音助手。"},
        ],
    },
]


class ConfigStore:
    """Manages provider configurations combining env defaults and local JSON overrides."""

    def __init__(self, env_path: Path = ENV_LOCAL_PATH, config_path: Path = LOCAL_CONFIG_PATH):
        self.env_path = env_path
        self.config_path = config_path
        self._data: Dict[str, Dict[str, Any]] = {}
        self.reload()

    def _build_defaults(self) -> Dict[str, Dict[str, Any]]:
        env = _parse_env_file(self.env_path)
        def get_env(key: str, default: str = "") -> str:
            return os.environ.get(key) or env.get(key) or default

        moss_platform = get_env("MOSS_PLATFORM_URL", "https://platform.moss.cn/")
        moss_eps = resolve_moss_endpoints(moss_platform)
        if get_env("MOSS_WS_URL"):
            moss_eps["ws_url"] = get_env("MOSS_WS_URL")
        if get_env("MOSS_API_BASE_URL"):
            moss_eps["api_base_url"] = get_env("MOSS_API_BASE_URL")

        return {
            "moss_live": {
                "platform_url": moss_eps["platform_url"],
                "api_base_url": moss_eps["api_base_url"],
                "ws_url": moss_eps["ws_url"],
                "api_key": get_env("MOSS_API_KEY", ""),
                "model": get_env("MOSS_MODEL", "moss-live-1.1"),
                "voice_id": "6c3152b1-1d4f-4e49-ade3-09f447712fec",
                "reply_language": "zh",
                "scenario_preset": "normal",
                "persona_name": "MOSS",
                "instructions": "你是用户的全双工实时多模态助手，语气自然亲切、回答简洁口语化；当开启摄像头时，能结合实时画面直接回答问题。",
                "idle_timeout_s": 0,
            },
            "gemini_live": {
                "api_key": get_env("GEMINI_API_KEY", ""),
                "ws_url": "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
                "model": get_env("GEMINI_MODEL", "gemini-2.5-flash-native-audio-preview-12-2025"),
                "voice_id": "Aoede",
                "instructions": "你是自然简洁的多模态实时语音助手，默认用中文交流，支持结合摄像头画面回答问题。",
            },
            "openai_realtime": {
                "api_key": get_env("OPENAI_API_KEY", ""),
                "ws_url": "wss://api.openai.com/v1/realtime",
                "model": get_env("OPENAI_MODEL", "gpt-realtime"),
                "api_mode": get_env("OPENAI_REALTIME_API_MODE", "ga"),
                "voice_id": "marin",
                "instructions": "你是自然友好的实时语音助手，请使用简洁口语化的中文回复。",
            },
            "qwen_omni": {
                "api_key": get_env("DASHSCOPE_API_KEY", ""),
                "ws_url": "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
                "model": get_env("QWEN_OMNI_MODEL", "qwen-omni-turbo-realtime"),
                "voice_id": "Chelsie",
                "instructions": "你是通义千问实时音视频助手，请用自然简洁的中文交流。",
            },
            "doubao_realtime": {
                "api_key": get_env("DOUBAO_API_KEY", "") or get_env("DOUBAO_ACCESS_KEY", ""),
                "app_id": get_env("DOUBAO_APP_ID", ""),
                "app_key": "PlgvMymc7f3tQnJ6",
                "resource_id": get_env("DOUBAO_RESOURCE_ID", "volc.speech.dialog"),
                "ws_url": "wss://openspeech.bytedance.com/api/v3/realtime/dialogue",
                "model": "volc.speech.dialog",
                "voice_id": "zh_female_vv_jupiter_bigtts",
                "instructions": "你是豆包实时语音助手，语气轻松自然、回答简明。",
            },
            "custom_realtime": {
                "ws_url": get_env("CUSTOM_WS_URL", ""),
                "api_key": get_env("CUSTOM_API_KEY", ""),
                "model": get_env("CUSTOM_MODEL", "gpt-4o-realtime-preview"),
                "auth_mode": "bearer",
                "api_mode": "beta",
                "sample_rate": "24000",
                "voice_id": "alloy",
                "instructions": "你是用户的实时语音助手，请用简洁的中文回复。",
            },
        }

    def reload(self) -> None:
        self._data = self._build_defaults()
        if self.config_path.exists():
            try:
                saved = json.loads(self.config_path.read_text(encoding="utf-8"))
                if isinstance(saved, dict):
                    for pid, pcfg in saved.items():
                        if pid in self._data and isinstance(pcfg, dict):
                            for k, v in pcfg.items():
                                # Never overwrite valid env key with empty string from partial save
                                if k == "api_key" and not v and self._data[pid].get("api_key"):
                                    continue
                                self._data[pid][k] = v
            except Exception:
                pass
        # Always normalize MOSS endpoints if platform_url changed
        if "moss_live" in self._data:
            eps = resolve_moss_endpoints(self._data["moss_live"].get("platform_url", ""))
            self._data["moss_live"]["api_base_url"] = eps["api_base_url"]
            self._data["moss_live"]["ws_url"] = eps["ws_url"]

    def get_provider_config(self, provider_id: str, overrides: Dict[str, Any] = None) -> Dict[str, Any]:
        base = copy.deepcopy(self._data.get(provider_id, {}))
        if overrides:
            for k, v in overrides.items():
                if v is None:
                    continue
                if k == "api_key" and (v == "" or "••••" in str(v)):
                    continue
                base[k] = v
        if provider_id == "moss_live":
            eps = resolve_moss_endpoints(base.get("platform_url", ""))
            base["api_base_url"] = eps["api_base_url"]
            base["ws_url"] = eps["ws_url"]
        return base

    def update_provider_config(self, provider_id: str, updates: Dict[str, Any]) -> Dict[str, Any]:
        if provider_id not in self._data:
            raise ValueError(f"Unknown provider: {provider_id}")
        cur = self._data[provider_id]
        for k, v in updates.items():
            if v is None:
                continue
            if k == "api_key" and "••••" in str(v):
                continue
            cur[k] = v
        if provider_id == "moss_live" and "platform_url" in updates:
            eps = resolve_moss_endpoints(cur["platform_url"])
            cur["api_base_url"] = eps["api_base_url"]
            cur["ws_url"] = eps["ws_url"]
        self._save()
        return self.get_public_provider(provider_id)

    def _save(self) -> None:
        self.config_path.parent.mkdir(parents=True, exist_ok=True)
        self.config_path.write_text(
            json.dumps(self._data, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    def get_public_provider(self, provider_id: str) -> Dict[str, Any]:
        meta = next((p for p in PROVIDER_CATALOG if p["id"] == provider_id), None)
        if meta is None:
            raise ValueError(f"Unknown provider: {provider_id}")
        cfg = copy.deepcopy(self._data.get(provider_id, {}))
        has_key = bool(cfg.get("api_key"))
        cfg["api_key_masked"] = mask_secret(cfg.get("api_key", ""))
        cfg["has_api_key"] = has_key
        cfg["api_key"] = ""  # Never expose raw secret to browser GET
        return {
            **copy.deepcopy(meta),
            "configured": has_key and (provider_id != "custom_realtime" or bool(cfg.get("ws_url"))),
            "config": cfg,
        }

    def list_public_providers(self) -> List[Dict[str, Any]]:
        return [self.get_public_provider(p["id"]) for p in PROVIDER_CATALOG]
