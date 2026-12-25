# -*- coding: utf-8 -*-
"""FastAPI 入口：挂载 /agent 路由，退出时释放 http 客户端。"""
import asyncio
import os
from contextlib import asynccontextmanager, suppress

from fastapi import Depends, FastAPI

from app import observability
from app.after_sale_rules import PolicyConfigError
from app.graph1 import runtime as graph_runtime
from app.http_client import close_client
from app.logging import log
from app.milvus import close_milvus, preload_milvus
from app.redis_client import init_redis, close_redis
from app.routes.auth import verify_internal_token
from app.routes.chat import chat_router
from app.routes.internal import internal_router
from app.routes.observability import observability_router
from app.routes.stream import stream_router
from app.trace_context import TraceIdMiddleware
from dotenv import load_dotenv
load_dotenv(override=True)

@asynccontextmanager
async def lifespan(_: FastAPI):
    log.info("agent service start")
    await init_redis(os.environ["REDIS_URL"])
    try:
        # checkpointer（生产 Postgres）与 graph1 编译图随应用启动初始化；失败直接阻止启动
        await graph_runtime.init_runtime()
        log.info("graph1 runtime initialized")
        try:
            # 建连 + load_collection 是同步阻塞活：放线程里，并挪出请求路径（否则冷启动慢在第一个用户身上）
            await asyncio.to_thread(preload_milvus)
            log.info("milvus preloaded")
        except Exception as e:
            # 向量检索不是主链路：预热失败只告警，工具首次调用会再懒加载一次
            log.warning("milvus preload failed: %r", e)
        try:
            # 意图示例 embedding 索引预热（首次启动写入 seed；已存在只 load）
            # 失败不阻断启动，首次路由会按“无召回 → clarify”策略降级
            router = graph_runtime.get_router()
            if router is not None:
                await asyncio.wait_for(router.prewarm(), timeout=20)
                log.info("intent router examples prewarmed")
        except Exception as e:
            log.warning("intent router prewarm failed: %r", e)
        # 政策索引健康检查 + 首次告警快照：政策版本变更后若忘记重建 policies，启动日志提前暴露（不阻断服务）
        try:
            await observability.refresh_policy_index_and_alerts()
        except PolicyConfigError as e:
            log.warning("policy index check skipped (policy config invalid): %r", e)
        except Exception as e:
            log.warning("policy index check failed: %r", e)
        monitor_task = asyncio.create_task(observability.alert_monitor_loop())
        try:
            yield
        finally:
            monitor_task.cancel()
            with suppress(asyncio.CancelledError):
                await monitor_task
    finally:
        await close_client()
        await close_redis()
        await asyncio.to_thread(close_milvus)
        await graph_runtime.shutdown_runtime()


app = FastAPI(lifespan=lifespan)
app.add_middleware(TraceIdMiddleware)
app.include_router(chat_router)
app.include_router(stream_router)
app.include_router(observability_router)
app.include_router(internal_router)


@app.get("/health")
async def health():
    """无敏感信息的基础存活探针，供容器/负载均衡检查。"""
    return {"status": "ok"}


@app.get("/health/policy-index", dependencies=[Depends(verify_internal_token)])
async def policy_index_health():
    """政策向量索引健康检查：返回当前政策版本、集合是否存在/已加载/是否含当前版本。

    同时刷新 Prometheus gauge 与进程内告警快照，避免告警状态停留在启动时。
    """
    status, _ = await observability.refresh_policy_index_and_alerts()
    return {"ok": bool(status.get("available")), **status}
if __name__ == "__main__":
    import uvicorn
    uvicorn.run("app.main:app", host="127.0.0.1", port=8000, reload=True)