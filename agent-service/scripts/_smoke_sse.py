# -*- coding: utf-8 -*-
"""临时冒烟：对本地 SSE 端点发一次请求，打印响应头与逐帧到达时间。"""
import json
import time

import httpx

URL = "http://127.0.0.1:8010/agent/chat/stream"
PAYLOAD = {"message": "你好", "conversationId": 1, "currentMessageId": 1, "userId": 8}

t0 = time.perf_counter()
with httpx.stream("POST", URL, json=PAYLOAD, timeout=40, trust_env=False) as r:
    print("status:", r.status_code)
    for k in ("content-type", "cache-control", "x-accel-buffering", "connection"):
        print(f"{k}: {r.headers.get(k)}")

    buf = ""
    shown = 0
    for chunk in r.iter_text():
        buf += chunk
        while "\n\n" in buf:
            frame, buf = buf.split("\n\n", 1)
            ms = int((time.perf_counter() - t0) * 1000)
            print(f"[{ms:5d}ms] {frame!r}")
            shown += 1
            if shown >= 12:
                raise SystemExit(0)
