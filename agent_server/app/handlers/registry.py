from __future__ import annotations

from app.handlers.agentic_brain import AgenticMobileHandler
from app.handlers.base import BaseAppGroupHandler
from app.handlers.rule_and_llm import RuleFsmHandler
from app.handlers.wechat_cs_agent import WeChatCustomerServiceHandler
from app.handlers.wechat_douyin import DouyinMsgHandler, WeChatMsgHandler
from app.handlers.wechat_video_archive import WeChatVideoArchiveHandler
from app.handlers.workflow_dsl import WorkflowDslHandler


class HandlerRegistry:
    def __init__(self) -> None:
        brain = AgenticMobileHandler()
        self._handlers: dict[str, BaseAppGroupHandler] = {
            "wechat_msg_check": WeChatMsgHandler(),
            "wechat_video_archive": WeChatVideoArchiveHandler(),
            "wechat_cs_agent": WeChatCustomerServiceHandler(),
            "workflow_dsl": WorkflowDslHandler(),
            "douyin_msg_check": DouyinMsgHandler(),
            "rule_fsm": RuleFsmHandler(),
            "agentic_mobile": brain,
            "text_llm": brain,
            "hybrid_vision": brain,
        }

    def register(self, handler_type: str, handler: BaseAppGroupHandler) -> None:
        self._handlers[handler_type] = handler

    def get(self, handler_type: str) -> BaseAppGroupHandler:
        handler = self._handlers.get(handler_type)
        if handler is None:
            raise ValueError(f"Unknown handler_type: {handler_type}")
        return handler


handler_registry = HandlerRegistry()
