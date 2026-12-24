from app.redis_client import get_redis


async def focus_current(key:str):
    redis = await get_redis()
    return await redis.get(key)["current"]

async def focus_prev(key:str):
    redis = await get_redis()
    return await redis.get(key)["prev"]

async def focus_last_id(key:str):
    redis = await get_redis()
    return await redis.get(key)["last_mentioned_id"]

async def focus_last_in(key:str):
    redis = await get_redis()
    return await redis.get(key)["last_mentioned_in"]





