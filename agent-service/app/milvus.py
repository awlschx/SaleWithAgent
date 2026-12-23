import threading
from pathlib import Path

from pymilvus import MilvusClient

from app.logging import log

_PROJECT_ROOT = Path(__file__).resolve().parent.parent
_URI = (_PROJECT_ROOT / "data" / "milvus.db").as_posix()
_client: MilvusClient | None = None
# 跨进程重新打开数据库后集合处于 released 状态，检索前必须 load
_COLLECTIONS = ("products", "policies", "user_memories", "intent_examples")
# 懒加载加锁：并发首请求可能同时进来，没有锁会重复建连/重复 load
_lock = threading.Lock()


def get_milvus() -> MilvusClient:
    """同步取 client。只允许在启动预热或工具线程（asyncio.to_thread）里调用，禁止在事件循环里直接调。"""
    global _client
    if _client is not None:
        return _client
    with _lock:
        if _client is None:
            client = MilvusClient(uri=_URI)
            for collection in _COLLECTIONS:
                if client.has_collection(collection):
                    client.load_collection(collection)
            _client = client
    return _client


def preload_milvus() -> None:
    """启动预热：把建连 + load_collection 挪出请求路径（同步函数，供 lifespan 用 to_thread 调）。"""
    get_milvus()


def close_milvus() -> None:
    global _client
    with _lock:
        client, _client = _client, None
    if client is None:
        return
    try:
        client.close()
    except Exception as e:
        # 关闭失败不影响进程退出，但必须留痕
        log.warning("milvus close failed: %r", e)
