"""Pluggable Live model provider adapter registry."""
from __future__ import annotations

from typing import Any, Dict, Optional, Type

from server.providers.base import LiveProviderAdapter, ToolExecutorFn
from server.providers.custom_realtime import CustomRealtimeAdapter
from server.providers.doubao_realtime import DoubaoRealtimeAdapter
from server.providers.gemini_live import GeminiLiveAdapter
from server.providers.moss_live import MossLiveAdapter
from server.providers.openai_realtime import OpenAIRealtimeAdapter
from server.providers.qwen_omni import QwenOmniAdapter
from server.protocol import EmitAudioFn, EmitJsonFn

ADAPTER_REGISTRY: Dict[str, Type[LiveProviderAdapter]] = {
    "moss_live": MossLiveAdapter,
    "gemini_live": GeminiLiveAdapter,
    "openai_realtime": OpenAIRealtimeAdapter,
    "qwen_omni": QwenOmniAdapter,
    "doubao_realtime": DoubaoRealtimeAdapter,
    "custom_realtime": CustomRealtimeAdapter,
}


def create_adapter(
    provider_id: str,
    config: Dict[str, Any],
    emit_json: EmitJsonFn,
    emit_audio: EmitAudioFn,
    tool_executor: Optional[ToolExecutorFn] = None,
) -> LiveProviderAdapter:
    cls = ADAPTER_REGISTRY.get(provider_id)
    if cls is None:
        raise ValueError(f"Unsupported Live provider: {provider_id}")
    return cls(config=config, emit_json=emit_json, emit_audio=emit_audio, tool_executor=tool_executor)
