# -*- coding: utf-8 -*-
"""Java → Python 内部治理接口（仅内网/内部 token；不暴露给用户前端）。"""
from fastapi import APIRouter, Depends, Header, HTTPException
from pydantic import BaseModel

from app.logging import log
from app.routes.auth import verify_internal_token
from app.semantic_memory import clear_user_memories, sync_memory_vector

internal_router = APIRouter(
    prefix="/internal",
    dependencies=[Depends(verify_internal_token)],
)


@internal_router.post("/profile/memory/clear")
async def clear_profile_memory(
    x_user_id: str | None = Header(default=None, alias="X-User-Id"),
):
    """Java 用户清除画像时调用：删除 Milvus user_memories 中该用户向量。"""
    try:
        user_id = int(str(x_user_id or "").strip())
    except ValueError:
        raise HTTPException(status_code=400, detail="invalid user id")
    if user_id <= 0:
        raise HTTPException(status_code=400, detail="invalid user id")
    ok = await clear_user_memories(user_id)
    log.info("internal semantic memory clear userId=%s ok=%s", user_id, ok)
    return {"ok": bool(ok), "userId": user_id}


class MemoryVectorSyncRequest(BaseModel):
    memoryId: int
    userId: int
    memoryType: str = "conversation_summary"
    content: str
    sourceId: str = ""


@internal_router.post("/profile/memory/vector-sync")
async def sync_profile_memory_vector(
    body: MemoryVectorSyncRequest,
    x_user_id: str | None = Header(default=None, alias="X-User-Id"),
):
    """Java 语义记忆重试任务调用：为权威 MySQL 记忆补齐 Milvus 向量（幂等 upsert）。"""
    try:
        header_user_id = int(str(x_user_id or "").strip())
    except ValueError:
        raise HTTPException(status_code=400, detail="invalid user id")
    if header_user_id != body.userId or body.userId <= 0 or body.memoryId <= 0:
        raise HTTPException(status_code=400, detail="invalid user id / memory id")
    ok = await sync_memory_vector(
        str(body.memoryId), body.userId, body.memoryType, body.content, body.sourceId,
    )
    if not ok:
        raise HTTPException(status_code=503, detail="vector sync unavailable")
    return {"ok": True, "memoryId": body.memoryId}
