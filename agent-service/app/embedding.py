# -*- coding: utf-8 -*-
"""共用的 embedding 客户端工厂（商品工具与政策索引建库共用同一模型/维度配置）。"""
import os

from langchain_openai import OpenAIEmbeddings
from pydantic import SecretStr

EMBED_DIM = 1024


def create_embedding_model(*, dimensions: int = EMBED_DIM) -> OpenAIEmbeddings:
    """与商品向量一致的 text-embedding-v4 / 1024 维配置。"""
    return OpenAIEmbeddings(
        model="text-embedding-v4",
        api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
        base_url="https://dashscope.aliyuncs.com/compatible-mode/v1",
        chunk_size=10,
        check_embedding_ctx_length=False,
        dimensions=dimensions,
        timeout=float(os.environ.get("EMBED_TIMEOUT_S", "10")),
        max_retries=int(os.environ.get("EMBED_MAX_RETRIES", "1")),
    )
