# -*- coding: utf-8 -*-
"""Java → Python 内部治理接口（仅内网/内部 token；不暴露给用户前端）。"""
import os

from fastapi import APIRouter, Header, HTTPException

from app.logging import log
from app.semantic_memory import clear_user_memories

internal_router = APIRouter(prefix="/internal")


@internal_router.post("/profile/memory/clear")
async def clear_profile_memory(
    x_user_id: str | None = Header(default=None, alias="X-User-Id"),
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
):
    """Java 用户清除画像时调用：删除 Milvus user_memories 中该用户向量。"""
    expected = os.environ.get("INTERNAL_TOKEN", "")
    if expected and x_internal_token != expected:
        raise HTTPException(status_code=401, detail="invalid internal token")
    try:
        user_id = int(str(x_user_id or "").strip())
    except ValueError:
        raise HTTPException(status_code=400, detail="invalid user id")
    if user_id <= 0:
        raise HTTPException(status_code=400, detail="invalid user id")
    ok = await clear_user_memories(user_id)
    log.info("internal semantic memory clear userId=%s ok=%s", user_id, ok)
    return {"ok": bool(ok), "userId": user_id}
