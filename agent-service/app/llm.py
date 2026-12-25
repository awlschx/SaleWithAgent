# -*- coding: utf-8 -*-
"""模型实例：DashScope 的 OpenAI 兼容端点。

graph.py 里 `create_agent(llm, tools, ...)` 直接复用这个实例，
所以这里导出的是 LangChain 的 ChatOpenAI 对象，不是自己封装的函数。
"""

import os

from dotenv import load_dotenv
from langchain_openai import ChatOpenAI
from app.benchmark_timing import ModelTiming

load_dotenv()

# 单次 LLM 请求超时与 SDK 重试次数（B4）。整轮总预算由 app/turn_budget.py 控制：
# SDK 重试会让一次调用最长到 ~(max_retries+1)*timeout，但绝不会超过整轮 deadline。
LLM_TIMEOUT_S = float(os.environ.get("LLM_TIMEOUT_S", "20"))
LLM_MAX_RETRIES = int(os.environ.get("LLM_MAX_RETRIES", "1"))

llm = ChatOpenAI(
    model=os.environ.get("MODEL_NAME", "qwen-plus"),
    api_key=os.environ["DASHSCOPE_API_KEY"],
    base_url=os.environ.get(
        "DASHSCOPE_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"
    ),
    temperature=0.3,
    timeout=LLM_TIMEOUT_S,
    max_retries=LLM_MAX_RETRIES,
    # The callback itself checks the opt-in flag and benchmark trace at call time.
    callbacks=[ModelTiming()],
)
