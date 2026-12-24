from redis.asyncio import Redis
import os
from dotenv import load_dotenv
load_dotenv(override=True)


_redis: Redis|None = None


async def init_redis(url: str) -> None:
    global _redis
    _redis = Redis.from_url(
        url,
        decode_responses=True,        # 字符串自动解码
        socket_timeout=0.3,           # 慢 300ms 就当失败，不许拖垮主链路
        socket_connect_timeout=0.3,
        max_connections=50,
        health_check_interval=30,
    )
    await _redis.ping()


async def get_redis()-> Redis | None:
    global _redis
    if _redis is None:
       raise RuntimeError("redis not initialized")
    return _redis


async def close_redis():
    global _redis
    if _redis is not None:
        await _redis.aclose()
        _redis = None