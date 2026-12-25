# -*- coding: utf-8 -*-
"""可观测性暴露端点：Prometheus /metrics 与进程内告警快照 /health/alerts（均需 X-Internal-Token 鉴权）。"""
from fastapi import APIRouter, Depends
from fastapi.responses import Response

from app import metrics, observability
from app.alerts import get_alert_monitor
from app.routes.auth import verify_internal_token

observability_router = APIRouter(dependencies=[Depends(verify_internal_token)])


@observability_router.get("/metrics")
async def prometheus_metrics() -> Response:
    """Prometheus 抓取端点（默认文本 exposition）。"""
    payload, content_type = metrics.render_metrics()
    return Response(content=payload, media_type=content_type)


@observability_router.get("/health/alerts")
async def alert_health() -> dict:
    """最近一次滚动窗口告警快照（启动/后台周期刷新；无快照时即时计算一次）。"""
    snapshot = get_alert_monitor().snapshot()
    if snapshot is None:
        _, snapshot = await observability.refresh_policy_index_and_alerts()
    return {"ok": len(snapshot.get("active_alerts") or []) == 0, **snapshot}
