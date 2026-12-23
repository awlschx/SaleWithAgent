import httpx

"""全局配置http网络设置"""
_client: httpx.AsyncClient(trust_env=False) | None = None

#给client
def  get_client() -> httpx.AsyncClient:
    global _client
    if _client:
        return _client
    else:
        _client = httpx.AsyncClient(timeout=10,trust_env=False)
        return _client


#删client
async def close_client() -> None:
    global _client
    if _client:
        await _client.aclose()
        _client = None

