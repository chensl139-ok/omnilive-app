"""Universal custom OpenAI-Realtime compatible Live provider adapter."""
from __future__ import annotations

from typing import Any, Dict, Optional

from server.providers.base import ToolExecutorFn
from server.providers.openai_realtime import OpenAIRealtimeAdapter
from server.protocol import EmitAudioFn, EmitJsonFn


class CustomRealtimeAdapter(OpenAIRealtimeAdapter):
    """Connects to any custom OpenAI-Realtime compatible WebSocket endpoint
    (e.g., Zhipu GLM-Realtime, StepFun, MiniMax, corporate proxy)."""

    provider_id = "custom_realtime"

    def __init__(
        self,
        config: Dict[str, Any],
        emit_json: EmitJsonFn,
        emit_audio: EmitAudioFn,
        tool_executor: Optional[ToolExecutorFn] = None,
    ) -> None:
        if not str(config.get("ws_url") or "").strip():
            raise ValueError("自定义 Live 接入需要填写 WebSocket URL。")
        super().__init__(config, emit_json, emit_audio, tool_executor=tool_executor)
