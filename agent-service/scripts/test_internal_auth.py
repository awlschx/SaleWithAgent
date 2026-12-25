# -*- coding: utf-8 -*-
"""Python Agent Service 入站鉴权（P0）单测：
- INTERNAL_TOKEN 未配置/空值时严格 fail-closed（返回 503，绝不放行）；
- /internal/*、/agent/chat、/agent/chat/stream、/metrics、/health/alerts、/health/policy-index
  均校验 X-Internal-Token（缺头或错误返回 401，正确 token 放行进入业务逻辑）；
- /health 作为无敏感信息的基础存活探针，无头返回 200 {"status": "ok"}。
"""
import asyncio
import os
import sys
from pathlib import Path
from unittest.mock import AsyncMock, patch

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

# 防止导入 app.main 时触发真实外部依赖或因缺少可选环境变量中断
os.environ.setdefault("JAVA_BASE_URL", "http://127.0.0.1:8080")
os.environ.setdefault("INTERNAL_TOKEN", "init-import-token")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import httpx  # noqa: E402
from app.main import app  # noqa: E402

PROTECTED_CASES = [
    ("POST", "/internal/profile/memory/clear", {"headers": {"X-User-Id": "8"}}),
    (
        "POST",
        "/internal/profile/memory/vector-sync",
        {
            "headers": {"X-User-Id": "8"},
            "json": {
                "memoryId": 1,
                "userId": 8,
                "memoryType": "conversation_summary",
                "content": "喜欢手冲咖啡",
                "sourceId": "conversation:1:turn:1",
            },
        },
    ),
    (
        "POST",
        "/agent/chat",
        {"json": {"message": "hi", "conversationId": 1, "currentMessageId": 2, "userId": 8}},
    ),
    (
        "POST",
        "/agent/chat/stream",
        {"json": {"message": "hi", "conversationId": 1, "currentMessageId": 2, "userId": 8}},
    ),
    ("GET", "/metrics", {}),
    ("GET", "/health/alerts", {}),
    ("GET", "/health/policy-index", {}),
]


async def _run_checks():
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        # 1. 基础存活探针 /health 无需 token，不暴露敏感信息
        r = await client.get("/health")
        assert r.status_code == 200 and r.json() == {"status": "ok"}, (r.status_code, r.text)

        # 2. INTERNAL_TOKEN 未配置 / 为空 / 全空格 → 一律 503 fail-closed
        for bad_env in (None, "", "   "):
            with patch.dict(os.environ, {} if bad_env is None else {"INTERNAL_TOKEN": bad_env}, clear=False):
                if bad_env is None:
                    os.environ.pop("INTERNAL_TOKEN", None)
                for method, path, kwargs in PROTECTED_CASES:
                    extra_headers = dict(kwargs.get("headers") or {})
                    extra_headers["X-Internal-Token"] = "" if bad_env is None else bad_env
                    resp = await client.request(
                        method,
                        path,
                        headers=extra_headers,
                        json=kwargs.get("json"),
                    )
                    assert resp.status_code == 503, f"fail-closed failed for {method} {path} env={bad_env!r}: {resp.status_code} {resp.text}"

        # 3. INTERNAL_TOKEN 已配置：缺头 / 错误 token → 一律 401
        with patch.dict(os.environ, {"INTERNAL_TOKEN": "test-secret-token"}, clear=False):
            for method, path, kwargs in PROTECTED_CASES:
                base_headers = dict(kwargs.get("headers") or {})
                # 缺失 X-Internal-Token
                r_missing = await client.request(method, path, headers=base_headers, json=kwargs.get("json"))
                assert r_missing.status_code == 401, f"missing header should 401 on {method} {path}: {r_missing.status_code}"

                # 错误 X-Internal-Token
                wrong_headers = {**base_headers, "X-Internal-Token": "wrong-token"}
                r_wrong = await client.request(method, path, headers=wrong_headers, json=kwargs.get("json"))
                assert r_wrong.status_code == 401, f"wrong header should 401 on {method} {path}: {r_wrong.status_code}"

            # 4. 正确 X-Internal-Token → 通过鉴权（stub 外部依赖验证核心受保护路由可正常返回 200）
            auth_headers = {"X-Internal-Token": "test-secret-token"}

            r_metrics = await client.get("/metrics", headers=auth_headers)
            assert r_metrics.status_code == 200, (r_metrics.status_code, r_metrics.text)

            with patch("app.routes.observability.observability.refresh_policy_index_and_alerts",
                       new=AsyncMock(return_value=({"available": True}, {"active_alerts": []}))):
                with patch("app.routes.observability.get_alert_monitor") as mon:
                    mon.return_value.snapshot.return_value = {"active_alerts": []}
                    r_alerts = await client.get("/health/alerts", headers=auth_headers)
                    assert r_alerts.status_code == 200 and r_alerts.json()["ok"] is True

            with patch("app.main.observability.refresh_policy_index_and_alerts",
                       new=AsyncMock(return_value=({"available": True, "policy_version": "test"}, {}))):
                r_policy = await client.get("/health/policy-index", headers=auth_headers)
                assert r_policy.status_code == 200 and r_policy.json()["ok"] is True

            with patch("app.routes.internal.clear_user_memories", new=AsyncMock(return_value=True)):
                r_clear = await client.post(
                    "/internal/profile/memory/clear",
                    headers={**auth_headers, "X-User-Id": "8"},
                )
                assert r_clear.status_code == 200 and r_clear.json() == {"ok": True, "userId": 8}

            with patch("app.routes.internal.sync_memory_vector", new=AsyncMock(return_value=True)):
                r_sync = await client.post(
                    "/internal/profile/memory/vector-sync",
                    headers={**auth_headers, "X-User-Id": "8"},
                    json={
                        "memoryId": 1,
                        "userId": 8,
                        "memoryType": "conversation_summary",
                        "content": "喜欢手冲咖啡",
                        "sourceId": "conversation:1:turn:1",
                    },
                )
                assert r_sync.status_code == 200 and r_sync.json() == {"ok": True, "memoryId": 1}

    print("OK Python 入站鉴权：fail-closed(503) / 缺头或错头(401) / 合法 token 放行 + /health 探针")


def test_internal_auth():
    asyncio.run(_run_checks())


if __name__ == "__main__":
    test_internal_auth()
