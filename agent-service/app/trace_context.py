# -*- coding: utf-8 -*-
"""跨服务 traceId 上下文与 FastAPI ASGI 中间件。

与 Java `TraceContext.HEADER = "X-Request-Id"` 对齐：
- 入站优先使用 Java/调用方传入的 X-Request-Id（校验 `[A-Za-z0-9._-]{1,64}`），缺失/非法时生成 32 位 uuid hex；
- ContextVar 贯穿 parser/planner/executor/responder/工具/线程池（asyncio.to_thread 会复制 Context）；
- 回写响应头 X-Request-Id，Python 调用 Java /internal 时继续带上同一个 X-Request-Id，
  Java TraceIdFilter 会把同一个 traceId 写入 MDC，实现 Java 网关 → Python Agent → Java 内部接口的日志串联；
- 日志格式由 app.logging 的 TraceIdLogFilter 注入 `[traceId:...]`。
"""
from __future__ import annotations

import logging
import re
import uuid
from contextvars import ContextVar

from starlette.datastructures import Headers, MutableHeaders

REQUEST_ID_HEADER = "X-Request-Id"
TRACE_ID_PATTERN = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
_trace_id_var: ContextVar[str] = ContextVar("trace_id", default="-")


def new_trace_id() -> str:
    return uuid.uuid4().hex


def resolve_trace_id(value: str | None) -> str:
    if value:
        value = value.strip()
        if TRACE_ID_PATTERN.fullmatch(value):
            return value
    return new_trace_id()


def get_trace_id() -> str:
    """当前请求/任务 traceId；脱离 HTTP 上下文（脚本/单测）时为 '-'。"""
    return _trace_id_var.get() or "-"


def set_trace_id(trace_id: str):
    """设置 traceId，返回 ContextVar token（调用方负责 reset）。"""
    return _trace_id_var.set(trace_id or "-")


def reset_trace_id(token) -> None:
    _trace_id_var.reset(token)


def ensure_trace_id() -> str:
    """HTTP 上下文外（脚本/直接调工具）首次需要出站关联时生成并写入当前 Context。"""
    trace_id = get_trace_id()
    if trace_id == "-":
        trace_id = new_trace_id()
        _trace_id_var.set(trace_id)
    return trace_id


class TraceIdLogFilter(logging.Filter):
    """给每条 LogRecord 注入 trace_id，日志格式可直接使用 %(trace_id)s。"""

    def filter(self, record: logging.LogRecord) -> bool:
        record.trace_id = get_trace_id()
        return True


class TraceIdMiddleware:
    """纯 ASGI 中间件：保证 SSE 流式响应期间 ContextVar 仍然有效。"""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        trace_id = resolve_trace_id(Headers(scope=scope).get(REQUEST_ID_HEADER))
        token = set_trace_id(trace_id)

        async def send_with_trace(message):
            if message.get("type") == "http.response.start":
                MutableHeaders(scope=message)[REQUEST_ID_HEADER] = trace_id
            await send(message)

        try:
            await self.app(scope, receive, send_with_trace)
        finally:
            reset_trace_id(token)
