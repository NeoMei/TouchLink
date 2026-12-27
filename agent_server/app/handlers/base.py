from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from typing import Any, Literal

from pydantic import BaseModel, Field

from app.core.protocol import ObservationEnvelope, RpcExecutionResult


@dataclass
class TaskRuntimeContext:
    task_id: str
    tenant_id: str
    app_group_code: str
    input_payload: dict[str, Any]
    context_state: dict[str, Any] = field(default_factory=dict)
    step_count: int = 0
    max_steps: int = 12
    device_id: str = ""
    device_capabilities: list[str] = field(default_factory=list)
    installed_packages: list[str] = field(default_factory=list)
    skill_tips: list[str] = field(default_factory=list)


@dataclass
class AppGroupConfig:
    code: str
    name: str
    target_packages: list[str]
    policy: dict[str, Any]
    handler_type: str
    handler_config: dict[str, Any]


class HandlerDecision(BaseModel):
    kind: Literal["exec", "batch", "read_list", "observe", "complete", "fail", "human_intervention"]
    directive: dict[str, Any] | None = None
    context_patch: dict[str, Any] = Field(default_factory=dict)
    output_result: dict[str, Any] | None = None
    reason: str = ""


class BaseAppGroupHandler(ABC):
    @abstractmethod
    async def on_start(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
    ) -> HandlerDecision: ...

    @abstractmethod
    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision: ...
