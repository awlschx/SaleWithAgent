# -*- coding: utf-8 -*-
"""整轮预算与超时工具：一次对话请求从进入到返回（或发完 SSE）的总时间上限。

配置（环境变量）：
    TURN_BUDGET_S   整轮预算，默认 45s。必须小于 Java 同步链路 readTimeout=60s，
                    给 Java 落库/序列化/转发留余量；流式路径从请求进入起同样受此约束，
                    Java 侧 330s 异步超时只作为最后防线。
    LLM_TIMEOUT_S   单次 LLM 请求超时，默认 20s（见 app/llm.py）
    LLM_MAX_RETRIES 单次 LLM 请求 SDK 重试次数，默认 1
    EMBED_TIMEOUT_S / EMBED_MAX_RETRIES  向量化请求超时与重试（见 app/tools.py）

超时分两类，返回文案分开：
  - 整轮超时 / LLM 请求超时 -> TURN_TIMEOUT_FALLBACK（可重试）
  - 其他上游异常           -> 路由各自的“助手暂时不可用”文案
"""
import os
from time import monotonic

import httpx

TURN_BUDGET_S = float(os.environ.get("TURN_BUDGET_S", "45"))

TURN_TIMEOUT_FALLBACK = "本轮响应超时，请稍后再试。"
AGENT_ERROR_FALLBACK = "助手暂时不可用，请稍后再试。"


def new_deadline(seconds: float | None = None) -> float:
    """本轮截止时间（monotonic 秒）。seconds 传 None 时用全局预算（便于测试篡改）。"""
    return monotonic() + (TURN_BUDGET_S if seconds is None else seconds)


def remaining(deadline: float) -> float:
    return deadline - monotonic()


def is_timeout_error(exc: BaseException) -> bool:
    """识别超时异常：包括 asyncio TimeoutError、httpx 超时，以及被 LangChain 包着的
    openai.APITimeoutError（沿 __cause__/__context__ 链查找）。"""
    seen: set[int] = set()
    cur: BaseException | None = exc
    while cur is not None and id(cur) not in seen:
        seen.add(id(cur))
        if isinstance(cur, (TimeoutError, httpx.TimeoutException)):
            return True
        if "timeout" in type(cur).__name__.lower():
            return True
        cur = cur.__cause__ or cur.__context__
    return False
