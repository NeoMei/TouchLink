from __future__ import annotations

from app.handlers.base import BaseAppGroupHandler
from app.handlers.rule_and_llm import HybridLlmHandler, RuleFsmHandler
from app.handlers.wechat_douyin import DouyinMsgHandler, WeChatMsgHandler


class HandlerRegistry:
    def __init__(self) -> None:
        self._handlers: dict[str, BaseAppGroupHandler] = {
            "wechat_msg_check": WeChatMsgHandler(),
            "douyin_msg_check": DouyinMsgHandler(),
            "rule_fsm": RuleFsmHandler(),
            "text_llm": HybridLlmHandler(),
            "hybrid_vision": HybridLlmHandler(),
        }

    def register(self, handler_type: str, handler: BaseAppGroupHandler) -> None:
        self._handlers[handler_type] = handler

    def get(self, handler_type: str) -> BaseAppGroupHandler:
        handler = self._handlers.get(handler_type)
        if handler is None:
            raise ValueError(f"Unknown handler_type: {handler_type}")
        return handler


handler_registry = HandlerRegistry()
