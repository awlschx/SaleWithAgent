# -*- coding: utf-8 -*-
"""Python Agent Service 入站内部鉴权依赖（供 /agent/*、/internal/*、可观测性端点复用）。

安全策略：
- 严格 fail-closed：未配置或为空的 INTERNAL_TOKEN 一律拒绝请求（503），绝不放行；
- 使用 hmac.compare_digest 常量时间比较，防止时序侧信道；
- 每次请求动态读取环境变量，便于密钥轮换与单测隔离。
"""
import hmac
import os

from fastapi import Header, HTTPException


def verify_internal_token(
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> None:
    expected = (os.environ.get("INTERNAL_TOKEN") or "").strip()
    if not expected:
        raise HTTPException(
            status_code=503,
            detail="internal authentication not configured",
        )
    if not x_internal_token or not hmac.compare_digest(x_internal_token, expected):
        raise HTTPException(
            status_code=401,
            detail="invalid internal token",
        )
