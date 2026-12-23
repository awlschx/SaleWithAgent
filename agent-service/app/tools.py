import asyncio
import os
import re
from time import monotonic
from urllib.parse import quote

from typing import Annotated, Literal, get_args
import httpx
from langchain_core.tools import tool
from pydantic import BaseModel, Field, field_validator, model_validator
from redis.asyncio import Redis
import json
from langgraph.runtime import get_runtime

from app.after_sale_rules import (
    PolicyConfigError,
    PolicyNotEffectiveError,
    build_facts,
    evaluate_policy,
    get_policy,
)
from app import observability
from app.context import user_id_var
from app.embedding import create_embedding_model
from app.http_client import get_client
from app.logging import log
from app.metrics import extract_java_error_code
from app.trace_context import ensure_trace_id
from app.milvus import get_milvus
from app.policy_rag import (
    DEFAULT_MIN_SCORE as POLICY_RAG_MIN_SCORE,
    DEFAULT_TOP_K as POLICY_RAG_TOP_K,
    PolicyIndexError,
    search_policy_clauses,
)
from app.redis_client import get_redis
from app.search_ladder import (
    LADDER_BUDGET_S,
    Attempt,
    build_ladder,
    degrade_note,
    record,
    select,
)

EMBED_TIMEOUT_S = float(os.environ.get("EMBED_TIMEOUT_S", "10"))
EMBED_MAX_RETRIES = int(os.environ.get("EMBED_MAX_RETRIES", "1"))
embed_model = create_embedding_model()
JAVA_BASE_URL = os.environ["JAVA_BASE_URL"]


INTERNAL_TOKEN = os.environ["INTERNAL_TOKEN"]


def _milvus_search(query_emb: list[float], filt: str, limit: int):
    """同步检索，只能经 asyncio.to_thread 调用；超时由 pymilvus 自己的 timeout 兜。"""
    return get_milvus().search(
        collection_name="products",
        data=[query_emb],
        filter=filt,
        limit=limit,
        search_params={"metric_type": "COSINE", "params": {"ef": 128}},
        output_fields=["id", "price"],
        timeout=3.0,
        anns_field="vector",  # 以哪个向量列做检索
    )


async def _run_ladder(query_emb: list[float], attempts: list[Attempt]) -> tuple[list[dict], Attempt]:
    """按阶梯逐级检索，返回第一档有结果的 keeps 与所用档位；全空则返回最后一档。

    预算只保证"开始下一档之前"没超时，单档仍受 pymilvus timeout=3.0 约束，
    所以最坏耗时 ≈ LADDER_BUDGET_S + 一次调用超时。异常不在这里吞：由外层统一兜，
    因为 Milvus 挂了换条件重查也没用，重试只会放大故障。
    """
    deadline = monotonic() + LADDER_BUDGET_S
    used = attempts[-1]
    keeps: list[dict] = []

    for att in attempts:
        if att.level > 0 and monotonic() > deadline:
            log.warning("search ladder 预算耗尽，停在 L%d(%s)", att.level, att.name)
            break
        hits = await asyncio.to_thread(_milvus_search, query_emb, att.filt, att.limit)
        keeps = select(hits, att.threshold)
        used = att
        if keeps:
            break

    record(used.level)                                   # 触发率按"每次工具调用的最终档位"计
    if used.level > 0:
        log.warning("search ladder level=L%d(%s) filt=%r threshold=%.2f limit=%d kept=%d",
                    used.level, used.name, used.filt, used.threshold, used.limit, len(keeps))
    return keeps, used


def _parse_java_result(response, stage: str) -> tuple[str | None, str | None]:
    """解析 Java /internal 的 Result 响应（{code, message, data}）。

    返回 (data, error)：
      - (非空字符串, None)：正常有结果
      - ("", None)：上游 200 但确实没有数据（空串）
      - (None, "原因")：上游异常（HTTP 非 200 / 非 JSON / code 非 200 / data 为 null 或非字符串）

    N3：200 但 data 为空/null 不能当成功（否则模型收到空壳），统一按回表失败处理并退回 SQL 兜底。
    """
    if response.status_code != 200:
        return None, f"{stage} http={response.status_code}"
    try:
        body = response.json()
    except Exception as e:
        return None, f"{stage} invalid_json: {e!r}"
    if not isinstance(body, dict):
        return None, f"{stage} body_not_object"
    code = body.get("code")
    if code is not None and code not in (0, 200):
        return None, f"{stage} code={code} message={body.get('message')!r}"
    data = body.get("data")
    if data is None:
        return None, f"{stage} data_null"
    if not isinstance(data, str):
        return None, f"{stage} data_type={type(data).__name__}"
    data = data.strip()
    if not data:
        return "", None
    return data, None


# 商品库 category 枚举，必须与 products 表的实际取值一致（当前来自 products_seed_2000.sql：2000 条 / 40 个品类）；
# 换种子数据/改库时需要同步这里与 prompts/system.py。
ProductCategory = Literal[
    "手机", "平板电脑", "笔记本电脑", "耳机", "智能手表", "显示器",
    "鼠标", "键盘", "路由器", "音箱", "摄像头", "充电器", "移动电源", "U盘与硬盘",
    "扫地机器人", "电饭煲", "吹风机", "台灯", "空气净化器", "咖啡机", "跑步机",
    "T恤", "运动鞋", "牛仔裤", "双肩包", "墨镜", "机械手表",
    "洗发水", "面霜", "口红", "电动牙刷",
    "零食", "咖啡豆", "茶叶",
    "保温杯", "床品四件套", "瑜伽垫", "收纳箱",
    "宠物粮", "纸尿裤",
]
_CATEGORY_VALUES = frozenset(get_args(ProductCategory))
_CATEGORY_BY_LOWER = {c.lower(): c for c in _CATEGORY_VALUES}


class SearchProductsInput(BaseModel):
    """search_products 的参数 schema。

    category 在 JSON Schema 里仍是 40 个品类的严格枚举（给模型看），但校验时对模型
    偶发传出的枚举外值（如新库里不存在的「跳绳」「服饰」）做兜底：归一化为 None，
    不抛 Pydantic 错误（否则 ToolNode 会把错误文本喂回模型，整轮被一次工具调用打断）。
    """

    query: str = Field(description="用户输入的查询语句")
    category: ProductCategory | None = Field(
        default=None,
        description="商品分类，必须是枚举中的值（对应 products.category）。"
                    "用户只说了大类或场景（如 衣服/数码/家电/礼物）而无法确定具体品类时留空，"
                    "改用 2–3 个具体品类的 query 并行搜索；不确定就留空，不要硬套不存在的类目。",
    )
    price_max: float | None = Field(
        default=None, description="用户能接受的商品最高价格,单位元，没说不填，不能猜")
    price_min: float | None = Field(
        default=None, description="用户要求的商品最低价格,单位元，没说不填，不能猜")
    scene: str | None = Field(default=None, description="商品使用的场景")

    @field_validator("category", mode="before")
    @classmethod
    def _coerce_category(cls, v, info):
        if v is None:
            return None
        if isinstance(v, str):
            s = v.strip()
            if s in _CATEGORY_VALUES:
                return s
            if s.lower() in _CATEGORY_BY_LOWER:
                return _CATEGORY_BY_LOWER[s.lower()]
            log.warning("search_products 忽略未知 category=%r query=%r，按未指定分类检索",
                        v, info.data.get("query"))
            return None
        return None


@tool(args_schema=SearchProductsInput)
async def search_products(query: str,
                          category: ProductCategory | None = None,
                          price_max: float | None = None,
                          price_min: float | None = None,
                          scene: str | None = None):

    """
    按用户的描述搜索商品（综合百货：数码家电 / 服饰鞋包 / 美妆个护 / 食品 / 家居 / 母婴宠物）。
    大胆根据用户问题进行属性映射。
    用户表达购买/找商品意图时就调用本工具，词宽泛（如『衣服』『礼物』）也直接搜，不要先反问。
    query 要把用户的话改写成一句独立的商品描述：
      - 去掉"我想买""帮我看看"这类口语
      - 把代词补全（"那个""便宜点的"要结合上文补全）
      - 价格、数量不要写进 query，用 price_max / price_min 表达；尺码/容量/颜色可以写进 query
      - category 只填枚举里的商品分类；只能确定大类时留空，改用多路 query（每个方向一个具体品类）
    场景/送礼/人群类需求，query 禁止原话照传，必须翻译成具体商品词再搜：
    「送女朋友的礼物」→ 分三路 query="口红" / "面霜" / "零食"，可并行调用；
    「办公室提神」→ query="咖啡豆" / "茶叶"；
    「换季衣服」→ query="T恤" / "牛仔裤"。
    判断标准：query 里出现的词应该能和商品名或分类直接对上。
    """

    # 自描述输出：LLM 做不了 tool_call_id 配对，多路并行时靠这行知道每份结果属于哪个方向
    head = f"检索方向：{query}\n"
    # 直接调用（脚本/单测）不经过 pydantic 校验时也做一次防御，避免把不存在的 category 带进过滤条件
    if isinstance(category, str):
        category = category.strip()
        if category not in _CATEGORY_VALUES:
            if category.lower() in _CATEGORY_BY_LOWER:
                category = _CATEGORY_BY_LOWER[category.lower()]
            else:
                log.warning("search_products 忽略未知 category=%r query=%r，按未指定分类检索",
                            category, query)
                category = None
    elif category is not None:
        category = None

    user_id = user_id_var.get(None)
    if user_id is None:
        # 只会在"请求外直接调工具"（脚本/单测）时发生；真实请求由 chat.py 先 set
        log.error("search_products 缺少 user_id 上下文")
        return head + "商品检索缺少用户上下文，请稍后再试。"

    payload = {
        "query":query,
        "slot":{
            "category":category or None,
            "priceMax":price_max,
            "priceMin":price_min,
            "scene":scene or None,

        },
    }

    #给java发请求
    client: httpx.AsyncClient = get_client()
    try:
        # ② 向量检索：过滤条件在 Milvus 内做 pre-filter；零命中按阶梯逐级放宽（N2）
        query_emb = await embed_model.aembed_query(query)
        # pymilvus 的 search 是同步阻塞调用：扔进线程池，别卡住事件循环（多路并行时会被串行化）
        # 超时交给 pymilvus 的 timeout 兜；外层不要再套 asyncio.wait_for —— 线程不可取消，只会泄漏
        attempts = build_ladder(category=category, price_max=price_max, price_min=price_min)
        keeps, used = await _run_ladder(query_emb, attempts)
        ids = [i["id"] for i in keeps]
        if not ids:
            return head + "没有找到符合条件的商品。"
        # 降级结果要如实说明放宽了什么，否则模型会把"近邻商品"当严格命中讲给用户
        note = degrade_note(used, had_category=bool(category),
                            had_price=price_max is not None or price_min is not None)

        # ③ 回表：价格/库存以业务库为准，向量库只给 id
        reback_started = monotonic()
        try:
            reback_response = await client.get(
                url=JAVA_BASE_URL+"/internal/products/rebackSearch",
                headers=_internal_headers(user_id),
                params={"ids": ids},
                timeout=10.0
            )
            reback_status = reback_response.status_code
            reback_text = reback_response.text[:200]
            reback_data, reback_err = _parse_java_result(reback_response, "reback")
            observability.record_java_call(
                tool="search_products", method="GET", path="/internal/products/rebackSearch",
                status_code=reback_status,
                error_code="none" if reback_err is None else f"http_{reback_status}",
                outcome="ok" if reback_err is None and reback_data else "error",
                duration_s=monotonic() - reback_started,
            )
        except httpx.HTTPError as e:
            reback_status, reback_text = 0, ""
            reback_data, reback_err = None, f"reback transport: {e!r}"
            timeout_error = isinstance(e, httpx.TimeoutException)
            observability.record_java_call(
                tool="search_products", method="GET", path="/internal/products/rebackSearch",
                status_code=0, error_code="timeout" if timeout_error else "transport",
                outcome="timeout" if timeout_error else "transport_error",
                duration_s=monotonic() - reback_started,
            )

        if reback_err is None and reback_data:
            return head + note + reback_data

        # N3：回表非 200 / 空 data / null / 契约异常 → 一律当回表失败，退回 SQL 兜底并留痕
        log.warning("reback failed status=%s reason=%s body=%s ids=%s，退回 SQL 兜底",
                    reback_status, reback_err or "empty_data", reback_text, ids[:5])

        # ① SQL 召回：对话里仍以它作兜底，向量阶段失败时能返回结果
        sql_started = monotonic()
        try:
            sql_response = await client.post(
                url=JAVA_BASE_URL + "/internal/products/search",
                json=payload,
                headers=_internal_headers(user_id),
                timeout=10.0,
            )
        except httpx.HTTPError as e:
            timeout_error = isinstance(e, httpx.TimeoutException)
            observability.record_java_call(
                tool="search_products", method="POST", path="/internal/products/search",
                status_code=0, error_code="timeout" if timeout_error else "transport",
                outcome="timeout" if timeout_error else "transport_error",
                duration_s=monotonic() - sql_started,
            )
            raise
        sql_data, sql_err = _parse_java_result(sql_response, "sql")
        observability.record_java_call(
            tool="search_products", method="POST", path="/internal/products/search",
            status_code=sql_response.status_code,
            error_code="none" if sql_err is None else f"http_{sql_response.status_code}",
            outcome="ok" if sql_err is None else "error",
            duration_s=monotonic() - sql_started,
        )
        if sql_err:
            log.error("search sql failed reason=%s status=%s body=%s",
                      sql_err, sql_response.status_code, sql_response.text[:200])
            if sql_response.status_code != 200:
                return head + f"商品搜索失败（HTTP {sql_response.status_code}），请稍后再试。"
            return head + "商品搜索失败（上游返回异常），请稍后再试。"
        if not sql_data:
            # 回表与 SQL 都正常返回但确实没有数据：这是"没找到"，不是"服务挂了"
            return head + "没有找到符合条件的商品。"
        return head + sql_data
    except Exception as e:
        # 工具异常会打断整轮对话（ToolNode 默认不吞异常），这里必须兜住
        log.error("search_products failed query=%s err=%r", query, e)
        return head + "商品检索暂时不可用，请稍后再试。"


@tool
async def get_review_summary(
    product_id: Annotated[int | None, Field(
        description="商品 id，必须来自当前展示或最近提及的商品。"
                    "用户说『它/这个/这款/那个』时留空，由系统自动补全；不要传商品名。",
    )] = None,
) -> str:
    """查询某件商品的评价总结：平均分、评价总数、各星级条数。

    用户问"评价怎么样""好不好用""口碑如何""大家怎么评价"时调用。
    不知道是哪件商品就不要猜，留空让系统按当前焦点补全。
    """
    focus = _focus_from_context()
    pid, err = _resolve_product_id(product_id, focus)
    if err:
        log.info("tool=get_review_summary rejected product_id=%s reason=%s", product_id, err)
        return err

    user_id = user_id_var.get(None)
    client: httpx.AsyncClient = get_client()
    started = monotonic()
    try:
        resp = await client.get(
            url=f"{JAVA_BASE_URL}/internal/products/{pid}/review",
            headers=_internal_headers(user_id),
            timeout=5.0,
        )
    except httpx.HTTPError as e:
        timeout_error = isinstance(e, httpx.TimeoutException)
        observability.record_java_call(
            tool="get_review_summary", method="GET", path=f"/internal/products/{pid}/review",
            status_code=0, error_code="timeout" if timeout_error else "transport",
            outcome="timeout" if timeout_error else "transport_error",
            duration_s=monotonic() - started,
        )
        log.error("tool=get_review_summary pid=%s http_error=%s", pid, e)
        return "评价查询暂时不可用，请稍后再试。"
    observability.record_java_call(
        tool="get_review_summary", method="GET", path=f"/internal/products/{pid}/review",
        status_code=resp.status_code, error_code="none" if resp.status_code == 200 else f"http_{resp.status_code}",
        outcome="ok" if resp.status_code == 200 else "error",
        duration_s=monotonic() - started,
    )

    if resp.status_code != 200:
        log.error("tool=get_review_summary pid=%s status=%s body=%s",
                  pid, resp.status_code, resp.text[:200])
        return "评价查询失败（上游返回异常），请稍后再试。"

    log.info("tool=get_review_summary pid=%s focus_hit=%s", pid, focus is not None)
    return _format_summary(pid, (resp.json() or {}).get("data") or {}, focus)


def _focus_from_context() -> dict | None:
    """从 LangGraph 运行时上下文取焦点；工具被单独调用（单测/脚本）时返回 None。"""
    try:
        ctx = get_runtime().context
    except Exception:
        return None
    if isinstance(ctx, dict):
        return ctx.get("focus")
    return getattr(ctx, "focus", None)


def _focus_items(focus: dict | None) -> list[dict]:
    return ((focus or {}).get("current") or {}).get("items") or []


def _allowed_ids(focus: dict | None) -> set[int]:
    """本会话允许查询的商品 id：当前展示 ∪ 上一次展示 ∪ 最近提及。"""
    ids: set[int] = set()
    for key in ("current", "prev"):
        for it in ((focus or {}).get(key) or {}).get("items") or []:
            try:
                ids.add(int(it["id"]))
            except (KeyError, TypeError, ValueError):
                continue
    last = (focus or {}).get("last_mentioned_id")
    if isinstance(last, int):
        ids.add(last)
    return ids


def _resolve_product_id(product_id: int | None, focus: dict | None) -> tuple[int | None, str | None]:
    """把"模型给的 id / 没给"解析成确定的商品 id；解析不了就返回给模型看的话术。"""
    allowed = _allowed_ids(focus)

    # ① 模型明确指定：必须是本会话候选里的商品
    if product_id is not None:
        try:
            pid = int(product_id)
        except (TypeError, ValueError):
            return None, "商品 id 必须是整数。请从当前候选商品里选一个。"
        if not allowed:
            # 没有焦点就等于没有任何"合法 id 来源"，这时放行只能放行幻觉
            return None, "当前会话还没有展示过商品，无法确认这个 id。请先用 search_products 搜索，或让用户说明商品。"
        if pid not in allowed:
            options = "、".join(str(i) for i in sorted(allowed))
            return None, f"商品 id={pid} 不在当前会话的候选商品里。可选 id：{options}。请从中选，或先重新搜索商品。"
        return pid, None

    # ② 没指定：最近提到的优先
    last = (focus or {}).get("last_mentioned_id")
    if isinstance(last, int):
        return last, None

    # ③ 当前只展示了一款
    items = _focus_items(focus)
    if len(items) == 1:
        try:
            return int(items[0]["id"]), None
        except (KeyError, TypeError, ValueError):
            pass

    # ④ 展示了多款：不猜，把候选列给模型去反问
    if items:
        brief = "、".join(f"id={it.get('id')} {it.get('name', '')}".strip() for it in items[:5])
        return None, f"当前展示了多款商品（{brief}）。请先确认用户问的是哪一款，或让用户说明。"

    return None, "当前还没有展示过商品。请先用 search_products 搜索，或让用户说明具体商品。"


def _format_summary(pid: int, data: dict, focus: dict | None) -> str:
    """把 Java 的 ReviewSummaryVO 转成模型能读的一段话。"""
    total = data.get("total") or 0
    name = next((it.get("name") for it in _focus_items(focus)
                 if str(it.get("id")) == str(pid)), None)
    label = (f"商品 （{name}）" if name else "")

    if not total:
        return f"{label} 目前还没有评价。"

    avg = data.get("average")
    dist = data.get("distribution") or {}
    dist_text = "，".join(f"{k}星 {v}条" for k, v in dist.items()) or "暂无分布数据"
    return f"{label} 的评价：共 {total} 条，平均 {avg} 分。星级分布：{dist_text}。"

_DETAIL_RE = re.compile(
    r"^(?P<id>\d+)\|(?P<name>.*?)规格\|(?P<spec>.*?)类别\|(?P<category>.*?)价格\|"
    r"(?P<price>[\d.]+)销量\|(?P<sales>\d+)库存\|(?P<stock>\d+)$",
    re.S,
)


def _format_product_detail(pid: int, raw: str, focus: dict | None) -> str:
    """把 Java 返回的详情行（id|名称规格|xx类别|xx价格|xx销量|x库存|x）转成模型好读的一段话。

    形态不符时原样返回（不丢数据、不猜字段）。
    """
    name = next((it.get("name") for it in _focus_items(focus)
                 if str(it.get("id")) == str(pid)), None)
    m = _DETAIL_RE.match(raw.strip())
    if not m:
        label = f"商品（{name}，id={pid}）" if name else f"商品（id={pid}）"
        return f"{label}的详细信息：{raw.strip()}"
    d = m.groupdict()
    label = f"商品（{d['name'] or name or pid}，id={d['id']}）"
    return (f"{label}的详细信息：规格：{d['spec']}；类别：{d['category']}；"
            f"价格：{d['price']}元；销量：{d['sales']}；库存：{d['stock']}。")


@tool
async def get_product_detail(
    product_id: Annotated[int | None, Field(
        description="商品 id，必须来自当前展示或最近提及的商品。"
                    "用户说『它/这个/这款/那个』时留空，由系统自动补全；不要传商品名。",
    )] = None,
) -> str:
    """查询某件商品的详细信息：规格、类别、价格、销量、库存。

    用户问"详细信息""有哪些规格/参数""多少钱""还有货吗/销量怎么样"等需要看商品详情时调用。
    不知道是哪件商品就不要猜，留空让系统按当前焦点补全。
    """
    focus = _focus_from_context()
    pid, err = _resolve_product_id(product_id, focus)
    if err:
        log.info("tool=get_product_detail rejected product_id=%s reason=%s", product_id, err)
        return err
    user_id = user_id_var.get(None)
    if user_id is None:
        log.error("tool=get_product_detail 缺少 user_id 上下文")
        return "商品详情查询缺少用户上下文，请稍后再试。"

    client: httpx.AsyncClient = get_client()
    started = monotonic()
    try:
        resp = await client.get(
            url=f"{JAVA_BASE_URL}/internal/products/{pid}",
            headers=_internal_headers(user_id),
            timeout=5.0,
        )
    except httpx.HTTPError as e:
        timeout_error = isinstance(e, httpx.TimeoutException)
        observability.record_java_call(
            tool="get_product_detail", method="GET", path=f"/internal/products/{pid}",
            status_code=0, error_code="timeout" if timeout_error else "transport",
            outcome="timeout" if timeout_error else "transport_error",
            duration_s=monotonic() - started,
        )
        log.error("tool=get_product_detail pid=%s http_error=%r", pid, e)
        return "商品详情查询暂时不可用，请稍后再试。"

    data, err = _parse_java_result(resp, "detail")
    observability.record_java_call(
        tool="get_product_detail", method="GET", path=f"/internal/products/{pid}",
        status_code=resp.status_code,
        error_code="none" if err is None else f"http_{resp.status_code}",
        outcome="ok" if err is None else "error",
        duration_s=monotonic() - started,
    )
    if err:
        log.error("tool=get_product_detail pid=%s reason=%s status=%s body=%s",
                  pid, err, resp.status_code, resp.text[:200])
        if resp.status_code != 200:
            return f"商品详情查询失败（HTTP {resp.status_code}），请稍后再试。"
        return "商品详情查询失败（上游返回异常），请稍后再试。"
    if not data:
        log.warning("tool=get_product_detail pid=%s empty data", pid)
        return "没有找到该商品的详细信息（可能已下架或不存在）。"

    log.info("tool=get_product_detail pid=%s focus_hit=%s", pid, focus is not None)
    return _format_product_detail(pid, data, focus)


# ---------------------------------------------------------------------------
# 订单 / 售后客服类只读工具（2026-12-20）
#
# Java /internal 新增的查询接口返回结构化 JSON（对象/数组），与商品接口的拼接文本不同：
#   - 解析统一走 _parse_java_json_result：HTTP 非 200、code 非 200/0、data=null 都算上游异常；
#     HTTP 400 + Result(code,message) 视为业务拒绝（如 40006 订单不存在、40005 优惠券失效）；
#   - 工具统一返回 JSON 字符串：{"ok": true, "data": ...} 或
#     {"ok": false, "error_code": "not_found|business_error|needs_clarification|upstream_error", "message": ...}；
#     graph1 的 executor 把它解析成结构化 evidence，responder 只根据 evidence 作答；
#   - 全部只读：preview_order 虽为 POST，但 Java 侧是 readOnly 试算（不落库、不核销、不扣库存）。
# ---------------------------------------------------------------------------

ORDER_STATUS_VALUES = ("all", "待支付", "待发货", "待收货", "已完成", "已取消")
ORDER_NOT_FOUND_CODE = 40006
AFTER_SALE_NOT_FOUND_CODE = 40013
AFTER_SALE_STATUS_VALUES = (
    "all", "PENDING_REVIEW", "APPROVED", "RETURNING", "COMPLETED", "REJECTED", "CANCELLED",
)


def _internal_headers(user_id) -> dict[str, str]:
    return {
        "X-Internal-Token": INTERNAL_TOKEN,
        "X-User-Id": str(user_id),
        # 与 Java TraceIdFilter 对齐：透传当前 traceId，Java 会把同一个值写入 MDC/日志
        "X-Request-Id": ensure_trace_id(),
    }


def _ok_result(data) -> str:
    return json.dumps({"ok": True, "data": data}, ensure_ascii=False)


def _err_result(error_code: str, message: str) -> str:
    return json.dumps({"ok": False, "error_code": error_code, "message": message}, ensure_ascii=False)


def _parse_java_json_result(response, stage: str):
    """解析结构化 Result<T>（data 可以是对象/数组）。返回 (data, err) 或 (None, err)。

    error_code 约定：
      - not_found: 订单/售后单不存在或不属于当前用户（Java ORDER_NOT_FOUND=40006 / AFTER_SALE_NOT_FOUND=40013）
      - business_error: Java 业务校验拒绝（如优惠券失效、商品不存在），message 可直接展示给用户
      - upstream_error: HTTP/JSON/契约异常，Python 侧只回复兜底文案并记日志
    """
    status = getattr(response, "status_code", 0)
    try:
        body = response.json()
        parse_err = None
    except Exception as e:
        body = None
        parse_err = repr(e)

    code = body.get("code") if isinstance(body, dict) else None
    message = body.get("message") if isinstance(body, dict) else None

    def err(error_code: str, msg: str, detail: str):
        return None, {"error_code": error_code, "message": msg, "detail": detail}

    if status != 200:
        if code in (ORDER_NOT_FOUND_CODE, AFTER_SALE_NOT_FOUND_CODE):
            default_msg = "订单不存在或无权查看" if code == ORDER_NOT_FOUND_CODE else "售后单不存在或无权查看"
            return err("not_found", str(message or default_msg),
                       f"{stage} http={status} code={code}")
        # Java GlobalExceptionHandler 对 BizException 返回 HTTP 400 + Result(code,message)
        if status == 400 and isinstance(code, int) and code != 401 and message:
            return err("business_error", str(message), f"{stage} http={status} code={code}")
        return err("upstream_error", f"{stage} http={status}",
                   f"{stage} http={status} code={code!r} parse_err={parse_err}")

    if not isinstance(body, dict):
        return err("upstream_error", f"{stage} invalid_body",
                   f"{stage} body_type={type(body).__name__} parse_err={parse_err}")
    if code is not None and code not in (0, 200):
        if code in (ORDER_NOT_FOUND_CODE, AFTER_SALE_NOT_FOUND_CODE):
            default_msg = "订单不存在或无权查看" if code == ORDER_NOT_FOUND_CODE else "售后单不存在或无权查看"
            return err("not_found", str(message or default_msg),
                       f"{stage} http={status} code={code}")
        if isinstance(code, int) and message:
            return err("business_error", str(message), f"{stage} http={status} code={code}")
        return err("upstream_error", f"{stage} code={code}", f"{stage} http={status} code={code}")
    data = body.get("data")
    if data is None:
        return err("upstream_error", f"{stage} data_null", f"{stage} http={status} data_null")
    return data, None


async def _internal_json_request(method: str, path: str, *, tool: str,
                                 params: dict | None = None,
                                 json_body: dict | None = None,
                                 timeout: float = 8.0):
    """调用 Java /internal 结构化只读接口；返回 (data, err)，任何网络异常都转成 err，不抛出。

    同时记录 Java 调用指标（失败率、40006/40013、超时）与 traceId 透传。
    """
    started = monotonic()
    user_id = user_id_var.get(None)
    if user_id is None:
        log.error("tool=%s 缺少 user_id 上下文", tool)
        return None, {"error_code": "no_user", "message": "缺少用户上下文", "detail": "no user_id"}
    client: httpx.AsyncClient = get_client()
    headers = _internal_headers(user_id)
    try:
        if method == "GET":
            resp = await client.get(url=f"{JAVA_BASE_URL}{path}", headers=headers,
                                    params=params or {}, timeout=timeout)
        else:
            resp = await client.post(url=f"{JAVA_BASE_URL}{path}", headers=headers,
                                     json=json_body, timeout=timeout)
    except httpx.HTTPError as e:
        duration = monotonic() - started
        timeout_error = isinstance(e, httpx.TimeoutException)
        observability.record_java_call(
            tool=tool, method=method, path=path, status_code=0,
            error_code="timeout" if timeout_error else "transport",
            outcome="timeout" if timeout_error else "transport_error",
            duration_s=duration,
        )
        log.error("tool=%s http_error path=%s trace_id=%s err=%r",
                  tool, path, ensure_trace_id(), e)
        return None, {"error_code": "upstream_error", "message": "transport",
                      "detail": f"{type(e).__name__}: {e}"}
    data, err = _parse_java_json_result(resp, tool)
    duration = monotonic() - started
    if err is None:
        error_code = "none"
        outcome = "ok"
    else:
        error_code = extract_java_error_code(err.get("detail"), resp.status_code)
        outcome = str(err.get("error_code") or "upstream_error")
    observability.record_java_call(
        tool=tool, method=method, path=path, status_code=resp.status_code,
        error_code=error_code, outcome=outcome, duration_s=duration,
    )
    # Java TraceIdFilter 会回写 X-Request-Id；记录不一致（例如被代理改写）便于排障
    echoed = resp.headers.get("X-Request-Id") if hasattr(resp, "headers") else None
    if echoed and echoed != headers.get("X-Request-Id"):
        log.warning("tool=%s traceId 回写不一致 sent=%s echoed=%s path=%s",
                    tool, headers.get("X-Request-Id"), echoed, path)
    return data, err


async def fetch_user_profile_snapshot(timeout: float = 0.5):
    """读取 Java 用户画像快照（显式偏好 + 行为推断标签）；失败降级为无画像，不阻塞对话。"""
    data, err = await _internal_json_request(
        "GET", "/internal/profile", tool="profile_read", timeout=timeout
    )
    if err is not None:
        log.warning("profile_read failed，按无画像继续 err=%s", err.get("detail") or err.get("message"))
        return None
    if not isinstance(data, dict):
        return None
    return data


async def save_explicit_preferences(source_id: str, preferences: list[dict],
                                    timeout: float = 2.0) -> bool:
    """把 parser 抽取的显式长期偏好候选提交 Java 校验落库；失败只记录，不影响当前回答。"""
    if not source_id or not preferences:
        return False
    items = []
    for p in preferences:
        if not isinstance(p, dict):
            continue
        attribute = str(p.get("attribute") or "").strip()
        attribute_label = str(p.get("attributeLabel") or p.get("attribute_label") or "").strip()
        value = str(p.get("value") or "").strip()
        evidence = str(p.get("evidence") or "").strip()
        cardinality = str(p.get("cardinality") or "multi").strip().lower()
        if cardinality not in ("single", "multi"):
            cardinality = "multi"
        if not attribute or not value or not evidence:
            continue
        items.append({
            "attribute": attribute,
            "attributeLabel": attribute_label or attribute,
            "value": value,
            "confidence": p.get("confidence", 0.8),
            "evidence": evidence,
            "cardinality": cardinality,
        })
    if not items:
        return False
    data, err = await _internal_json_request(
        "POST", "/internal/profile/preferences", tool="profile_write",
        json_body={"sourceId": source_id, "preferences": items}, timeout=timeout,
    )
    if err is not None:
        log.warning("profile_write failed source=%s err=%s", source_id, err.get("detail") or err.get("message"))
        return False
    return data is not None


async def _internal_agent_write_request(action: str, params: dict, idempotency_key: str,
                                         timeout: float = 10.0):
    """调用 Java Agent 写桥接（/internal/agent/writes/{action}）。

    返回 (data, err)；业务拒绝/幂等冲突属于确定失败（uncertain=False），
    网络超时/上游错误可能已执行，标记 uncertain=True，由回答提示用户先确认结果而不要盲目重试。
    """
    started = monotonic()
    user_id = user_id_var.get(None)
    if user_id is None:
        log.error("agent_write action=%s 缺少 user_id 上下文", action)
        return None, {"error_code": "no_user", "message": "缺少用户上下文", "uncertain": False}
    client: httpx.AsyncClient = get_client()
    headers = _internal_headers(user_id)
    headers["Idempotency-Key"] = idempotency_key
    path = f"/internal/agent/writes/{action}"
    try:
        resp = await client.post(url=f"{JAVA_BASE_URL}{path}", headers=headers,
                                 json=params or {}, timeout=timeout)
    except httpx.HTTPError as e:
        timeout_error = isinstance(e, httpx.TimeoutException)
        observability.record_java_call(
            tool=f"write:{action}", method="POST", path=path, status_code=0,
            error_code="timeout" if timeout_error else "transport",
            outcome="timeout" if timeout_error else "transport_error",
            duration_s=monotonic() - started,
        )
        log.error("agent_write action=%s http_error trace_id=%s uncertain=true err=%r",
                  action, ensure_trace_id(), e)
        return None, {"error_code": "uncertain", "message": "操作结果暂不确定，请稍后刷新确认",
                      "detail": f"{type(e).__name__}: {e}", "uncertain": True}
    data, err = _parse_java_json_result(resp, f"agent_write:{action}")
    duration = monotonic() - started
    observability.record_java_call(
        tool=f"write:{action}", method="POST", path=path,
        status_code=resp.status_code,
        error_code=("none" if err is None else extract_java_error_code(err.get("detail"), resp.status_code)),
        outcome=("ok" if err is None else str(err.get("error_code") or "upstream_error")),
        duration_s=duration,
    )
    if err is not None:
        err = dict(err)
        err["uncertain"] = err.get("error_code") not in ("business_error", "not_found")
    return data, err


def _service_error(tool: str, err: dict, fallback_message: str) -> str:
    """业务拒绝透传 Java 文案；上游异常统一兜底并留日志（不把内部细节/堆栈给模型）。"""
    code = str(err.get("error_code") or "upstream_error")
    if code in ("not_found", "business_error", "needs_clarification"):
        return _err_result(code, str(err.get("message") or ""))
    log.error("tool=%s error_code=%s detail=%s", tool, code, str(err.get("detail"))[:300])
    return _err_result("upstream_error", fallback_message)


def _clamp_page(v) -> int:
    try:
        n = int(v)
    except (TypeError, ValueError):
        return 1
    return n if n >= 1 else 1


def _clamp_size(v, *, default: int = 5, maximum: int = 20) -> int:
    try:
        n = int(v)
    except (TypeError, ValueError):
        return default
    if n < 1:
        return default
    return maximum if n > maximum else n


class ListMyOrdersInput(BaseModel):
    """list_my_orders 的参数 schema（与 Java /internal/orders 分页口径一致）。"""

    status: str = Field(
        default="all",
        description="订单状态过滤：all（全部）/待支付/待发货/待收货/已完成/已取消；用户只说“待发货的订单”时填该状态",
    )
    page: int = Field(default=1, description="页码，从 1 开始；小于 1 归一为 1")
    size: int = Field(default=5, description="每页条数，默认 5，最大 20（超过按 20 截断）")

    @field_validator("status", mode="before")
    @classmethod
    def _coerce_status(cls, v):
        s = "all" if v is None else str(v).strip()
        if not s or s.lower() == "all" or s in ("全部", "全部订单"):
            return "all"
        if s in ORDER_STATUS_VALUES:
            return s
        raise ValueError(f"status 必须是 {'/'.join(ORDER_STATUS_VALUES)} 之一")

    @field_validator("page", mode="before")
    @classmethod
    def _coerce_page(cls, v):
        return _clamp_page(v)

    @field_validator("size", mode="before")
    @classmethod
    def _coerce_size(cls, v):
        return _clamp_size(v, default=5, maximum=20)


class GetOrderDetailInput(BaseModel):
    """get_order_detail 参数 schema：order_no 必须原样来自用户消息/历史，禁止编造。"""

    order_no: str = Field(description="订单号（SG 开头），必须原样来自用户消息或最近对话，禁止编造")

    @field_validator("order_no", mode="before")
    @classmethod
    def _coerce_order_no(cls, v):
        if v is None:
            raise ValueError("order_no 不能为空")
        s = str(v).strip()
        if not s or len(s) > 64 or not re.fullmatch(r"[A-Za-z0-9_-]+", s):
            raise ValueError("order_no 为空或格式不合法")
        return s


class GetMyCouponsInput(BaseModel):
    """get_my_coupons 参数 schema。"""

    status: str = Field(default="all", description="all=全部；ok=未使用且未过期；dead=已使用或已过期")

    @field_validator("status", mode="before")
    @classmethod
    def _coerce_status(cls, v):
        s = "all" if v is None else str(v).strip().lower()
        if not s or s in ("all", "全部"):
            return "all"
        if s in ("ok", "dead"):
            return s
        raise ValueError("status 必须是 all/ok/dead 之一")


class EmptyToolInput(BaseModel):
    """无参数只读工具（list_available_coupons/get_cart/list_favorites/list_addresses）。"""
    pass


class PreviewOrderItem(BaseModel):
    """preview_order 的商品行参数。"""

    product_id: int = Field(description="商品 id，必须来自当前会话展示过的商品（焦点）")
    spec: str | None = Field(default=None, description="规格；不确定则留空，由 Java 按商品默认规格处理")
    quantity: int = Field(default=1, description="数量，正整数（1-999）")

    @field_validator("product_id", mode="before")
    @classmethod
    def _coerce_pid(cls, v):
        try:
            return int(v)
        except (TypeError, ValueError):
            raise ValueError("product_id 必须是整数")

    @field_validator("quantity", mode="before")
    @classmethod
    def _coerce_quantity(cls, v):
        if v is None:
            return 1
        try:
            n = int(v)
        except (TypeError, ValueError):
            raise ValueError("quantity 必须是正整数")
        if n < 1 or n > 999:
            raise ValueError("quantity 必须在 1-999 之间")
        return n


class PreviewOrderInput(BaseModel):
    """preview_order 参数 schema。"""

    items: list[PreviewOrderItem] = Field(description="要试算的商品行（1-20 条）")
    coupon_id: int | None = Field(
        default=None,
        description="用户优惠券 id（user_coupons.id，即 get_my_coupons 返回的 id，不是 templateId）；不指定就 null",
    )

    @field_validator("coupon_id", mode="before")
    @classmethod
    def _coerce_coupon_id(cls, v):
        if v is None or (isinstance(v, str) and not v.strip()):
            return None
        try:
            cid = int(v)
        except (TypeError, ValueError):
            raise ValueError("coupon_id 必须是整数")
        if cid <= 0:
            raise ValueError("coupon_id 必须为正整数")
        return cid

    @field_validator("items", mode="before")
    @classmethod
    def _check_items(cls, v):
        if v is None or isinstance(v, (str, dict)):
            raise ValueError("items 必须是商品行列表")
        items = list(v)
        if not items:
            raise ValueError("items 不能为空")
        if len(items) > 20:
            raise ValueError("items 最多 20 条")
        return items


class GetProductReviewsInput(BaseModel):
    """get_product_reviews 参数 schema。"""

    product_id: int | None = Field(
        default=None,
        description="商品 id，必须来自当前展示或最近提及的商品；用户说『它/这个』时留空，由系统按焦点补全；不要传商品名",
    )
    page: int = Field(default=1, description="页码，从 1 开始；小于 1 归一为 1")
    size: int = Field(default=5, description="每页条数，默认 5，最大 10（超过按 10 截断）")
    rating: int | None = Field(default=None, description="按星级筛选 1-5；不筛选留空")

    @field_validator("product_id", mode="before")
    @classmethod
    def _coerce_pid(cls, v):
        if v is None or (isinstance(v, str) and not v.strip()):
            return None
        try:
            return int(v)
        except (TypeError, ValueError):
            raise ValueError("product_id 必须是整数")

    @field_validator("page", mode="before")
    @classmethod
    def _coerce_page(cls, v):
        return _clamp_page(v)

    @field_validator("size", mode="before")
    @classmethod
    def _coerce_size(cls, v):
        return _clamp_size(v, default=5, maximum=10)

    @field_validator("rating", mode="before")
    @classmethod
    def _coerce_rating(cls, v):
        if v is None or (isinstance(v, str) and not v.strip()):
            return None
        try:
            r = int(v)
        except (TypeError, ValueError):
            raise ValueError("rating 必须是 1-5 的整数")
        if r < 1 or r > 5:
            raise ValueError("rating 必须在 1-5 之间")
        return r


@tool(args_schema=ListMyOrdersInput)
async def list_my_orders(status: str = "all", page: int = 1, size: int = 5) -> str:
    """查询当前登录用户的订单列表（只读）。

    用户问“我的订单/最近买了什么/订单到哪了/有哪些待发货订单/订单状态/能不能取消”等需要查看订单时调用。
    只能查当前用户自己的订单；status 可选 all/待支付/待发货/待收货/已完成/已取消；page 从 1 开始，size 最大 20。
    订单数据里没有物流公司、运单号、物流轨迹，不要编造这些信息。
    """
    data, err = await _internal_json_request(
        "GET", "/internal/orders", tool="list_my_orders",
        params={"status": status, "page": page, "size": size},
    )
    if err:
        return _service_error("list_my_orders", err, "订单查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict) or not isinstance(data.get("items"), list):
        log.error("tool=list_my_orders 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "订单查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=GetOrderDetailInput)
async def get_order_detail(order_no: str) -> str:
    """按订单号查询当前用户的一笔订单详情（只读）：状态、金额、商品明细、脱敏收货地址等。

    只有当用户消息或最近对话里明确出现订单号（SG 开头）时才调用；禁止自己编造订单号。
    用户只说“我的订单/最近订单”而没给订单号时，应调用 list_my_orders。
    订单不存在或不属于当前用户时返回统一错误，不要猜测原因。
    """
    data, err = await _internal_json_request(
        "GET", f"/internal/orders/{quote(order_no, safe='')}", tool="get_order_detail",
    )
    if err:
        return _service_error("get_order_detail", err, "订单详情查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict):
        log.error("tool=get_order_detail 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "订单详情查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=GetMyCouponsInput)
async def get_my_coupons(status: str = "all") -> str:
    """查询当前用户自己的优惠券（只读）。

    status=all 全部 / ok 可用（未使用且未过期）/ dead 已使用或已过期。
    用户问“我有什么券/我的券还能用吗/哪张券快过期”时调用。
    结果里的 id 是用户券 id（试算时作为 coupon_id）；templateId 是模板 id，不要混用。
    """
    data, err = await _internal_json_request(
        "GET", "/internal/coupons/mine", tool="get_my_coupons", params={"status": status},
    )
    if err:
        return _service_error("get_my_coupons", err, "优惠券查询暂时不可用，请稍后再试。")
    if not isinstance(data, list):
        log.error("tool=get_my_coupons 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "优惠券查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=EmptyToolInput)
async def list_available_coupons() -> str:
    """查询当前可领取的优惠券模板（只读）：面额、门槛、适用品类、有效天数、剩余可领数量。

    用户问“有什么券可以领/有哪些优惠券/还能领吗”时调用；不查询用户已领取的券（那用 get_my_coupons）。
    """
    data, err = await _internal_json_request("GET", "/internal/coupons/available", tool="list_available_coupons")
    if err:
        return _service_error("list_available_coupons", err, "优惠券查询暂时不可用，请稍后再试。")
    if not isinstance(data, list):
        log.error("tool=list_available_coupons 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "优惠券查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=PreviewOrderInput)
async def preview_order(items: list | None = None, coupon_id: int | None = None) -> str:
    """订单金额试算（只读：不落库、不扣库存、不核销优惠券）。

    用户问“这单用券后要付多少/总价多少/优惠后多少钱”时调用。items 至少一条，product_id 必须来自当前焦点商品；
    coupon_id 只在用户明确给出或对话中明确出现用户券 id 时填写（get_my_coupons 结果里的 id，不是 templateId）；
    拿不准就不要传 coupon_id，只试算商品金额。
    """
    payload_items = []
    for raw in items or []:
        if isinstance(raw, PreviewOrderItem):
            it = raw
        elif isinstance(raw, dict):
            it = PreviewOrderItem.model_validate(raw)
        else:
            return _err_result("business_error", "商品行格式不正确，请核对商品 id 和数量。")
        row = {"productId": it.product_id, "quantity": it.quantity}
        if it.spec:
            row["spec"] = it.spec
        payload_items.append(row)
    if not payload_items:
        return _err_result("business_error", "请先说明要试算哪件商品。")
    body = {"items": payload_items, "couponId": coupon_id}
    data, err = await _internal_json_request(
        "POST", "/internal/orders/preview", tool="preview_order", json_body=body,
    )
    if err:
        return _service_error("preview_order", err, "订单试算暂时不可用，请稍后再试。")
    if not isinstance(data, dict):
        log.error("tool=preview_order 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "订单试算暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=GetProductReviewsInput)
async def get_product_reviews(product_id: int | None = None, page: int = 1,
                              size: int = 5, rating: int | None = None) -> str:
    """查询某件商品的具体评价内容（分页，可按星级筛选，最多一页 10 条）。

    用户问“具体评价说了什么/差评集中在哪/看看几星评价”时调用；只问平均分/总数/星级分布用 get_review_summary。
    product_id 必须来自当前展示或最近提及的商品；用户说“它/这个”时留空按焦点补全，不要传商品名。
    """
    focus = _focus_from_context()
    pid, err_msg = _resolve_product_id(product_id, focus)
    if err_msg:
        log.info("tool=get_product_reviews rejected product_id=%s reason=%s", product_id, err_msg)
        code = "needs_clarification" if ("当前展示了多款商品" in err_msg or "请先确认" in err_msg) else "business_error"
        return _err_result(code, err_msg)

    params = {"page": page, "size": size}
    if rating is not None:
        params["rating"] = rating
    data, err = await _internal_json_request(
        "GET", f"/internal/products/{pid}/reviews", tool="get_product_reviews", params=params,
    )
    if err:
        return _service_error("get_product_reviews", err, "评价查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict) or not isinstance(data.get("items"), list):
        log.error("tool=get_product_reviews 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "评价查询暂时不可用，请稍后再试。")
    data = {**data, "productId": pid}
    return _ok_result(data)


@tool(args_schema=EmptyToolInput)
async def get_cart() -> str:
    """查询当前用户的购物车（只读）：商品行、数量、单价、小计、已选状态、总件数、已选金额。

    用户问“我购物车有什么/购物车一共多少钱”时调用。只能查当前用户自己的购物车。
    """
    data, err = await _internal_json_request("GET", "/internal/cart", tool="get_cart")
    if err:
        return _service_error("get_cart", err, "购物车查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict) or not isinstance(data.get("items"), list):
        log.error("tool=get_cart 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "购物车查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=EmptyToolInput)
async def list_favorites() -> str:
    """查询当前用户的收藏商品（只读，字段裁剪：id/名称/分类/价格/原价/库存/销量）。

    用户问“我的收藏/收藏了什么/之前收藏的那款”时调用。
    """
    data, err = await _internal_json_request("GET", "/internal/favorites", tool="list_favorites")
    if err:
        return _service_error("list_favorites", err, "收藏查询暂时不可用，请稍后再试。")
    if not isinstance(data, list):
        log.error("tool=list_favorites 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "收藏查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=EmptyToolInput)
async def list_addresses() -> str:
    """查询当前用户的收货地址（只读，手机号已脱敏为 phoneMasked）。

    用户问“我的收货地址/地址有哪些/默认地址是哪个”时调用。只能查当前用户自己的地址。
    """
    data, err = await _internal_json_request("GET", "/internal/addresses", tool="list_addresses")
    if err:
        return _service_error("list_addresses", err, "地址查询暂时不可用，请稍后再试。")
    if not isinstance(data, list):
        log.error("tool=list_addresses 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "地址查询暂时不可用，请稍后再试。")
    return _ok_result(data)


# ---------------------------------------------------------------------------
# 售后政策：结构化规则预检 + 政策 RAG 检索（2026-12-20）
#
# - precheck_after_sale：调用 Java /internal/aftersales/precheck（Java 规则元数据引擎是资格权威），
#   Python 政策仅负责把 Java 的 decision/reason_code/matched_rule_id 映射成 citation/guidance 解释；
#   只有 Java 响应缺少 decision 指标（旧版本兼容）时才回退 Python 规则并标注 decision_source=python_policy_fallback。
#   商品行/数量/金额同样以 Java 预检结果为准；不创建售后单，真正审核/退货/模拟退款在 Java。
#   Python 政策 app/policies/after_sale_policy.yaml 的规则/版本需与 Java after-sale-rules.json 对齐（CI 门禁）。
# - search_after_sale_policy：只做政策条款 RAG 检索与引用，不参与资格判定（避免 embedding 相似度当规则）。
# ---------------------------------------------------------------------------

AFTER_SALE_TYPE_VALUES = ("REFUND_ONLY", "RETURN_REFUND", "EXCHANGE")
_AFTER_SALE_TYPE_ALIASES = {
    "仅退款": "REFUND_ONLY",
    "退款": "REFUND_ONLY",
    "退货退款": "RETURN_REFUND",
    "退货": "RETURN_REFUND",
    "换货": "EXCHANGE",
}
_AFTER_SALE_STATUS_ALIASES = {
    "待审核": "PENDING_REVIEW",
    "已同意": "APPROVED",
    "退货待寄回": "APPROVED",
    "退货中": "RETURNING",
    "已完成": "COMPLETED",
    "已退款": "COMPLETED",
    "已退货退款": "COMPLETED",
    "已拒绝": "REJECTED",
    "已取消": "CANCELLED",
}


def _normalize_after_sale_status(value) -> str:
    s = "all" if value is None else str(value).strip()
    if not s or s.lower() == "all" or s in ("全部", "全部售后"):
        return "all"
    if s in _AFTER_SALE_STATUS_ALIASES:
        return _AFTER_SALE_STATUS_ALIASES[s]
    upper = s.upper()
    if upper in AFTER_SALE_STATUS_VALUES:
        return upper
    raise ValueError(
        "status 必须是 all / PENDING_REVIEW / APPROVED / RETURNING / COMPLETED / REJECTED / CANCELLED 之一"
    )


def _normalize_after_sale_type(value) -> str:
    s = "" if value is None else str(value).strip()
    if not s:
        raise ValueError("after_sale_type 不能为空")
    if s in _AFTER_SALE_TYPE_ALIASES:
        return _AFTER_SALE_TYPE_ALIASES[s]
    upper = s.upper()
    if upper in AFTER_SALE_TYPE_VALUES:
        return upper
    raise ValueError("after_sale_type 必须是 REFUND_ONLY / RETURN_REFUND / EXCHANGE 之一")


class SearchAfterSalePolicyInput(BaseModel):
    """search_after_sale_policy 参数 schema。"""

    query: str = Field(
        description="用户的售后政策问题或关键词（尽量保留用户原话里的政策关注点，如“签收后多久内能退/哪些状态能退/换货支持吗”）",
    )

    @field_validator("query", mode="before")
    @classmethod
    def _coerce_query(cls, v):
        if v is None:
            raise ValueError("query 不能为空")
        s = str(v).strip()
        if not s:
            raise ValueError("query 不能为空")
        if len(s) > 500:
            s = s[:500]
        return s


class PrecheckAfterSaleItemInput(BaseModel):
    """预检可选商品行：优先 order_item_id；没有时用 product_id(+spec) 由 Java 在订单行内解析。"""

    order_item_id: int | None = Field(
        default=None,
        description="订单商品行 id；只有用户消息/最近对话明确出现时才填，禁止编造",
    )
    product_id: int | None = Field(
        default=None,
        description="商品 id（可来自用户消息/最近对话/focus_products）；和 order_item_id 至少填一个，不确定时不要填",
    )
    spec: str | None = Field(default=None, description="规格（可选，同商品多规格时用于区分订单行）")
    quantity: int = Field(description="本次希望申请售后的数量，正整数")

    @field_validator("order_item_id", "product_id", mode="before")
    @classmethod
    def _coerce_opt_int(cls, v):
        if v is None or (isinstance(v, str) and not v.strip()):
            return None
        try:
            return int(v)
        except (TypeError, ValueError):
            raise ValueError("商品行/商品 id 必须是整数")

    @field_validator("spec", mode="before")
    @classmethod
    def _coerce_spec(cls, v):
        if v is None:
            return None
        s = str(v).strip()
        return s or None

    @field_validator("quantity", mode="before")
    @classmethod
    def _coerce_quantity(cls, v):
        try:
            n = int(v)
        except (TypeError, ValueError):
            raise ValueError("quantity 必须是正整数")
        if n <= 0:
            raise ValueError("quantity 必须是正整数")
        return n

    @model_validator(mode="after")
    def _need_item_or_product(self) -> "PrecheckAfterSaleItemInput":
        if self.order_item_id is None and self.product_id is None:
            raise ValueError("items 每项至少需要 order_item_id 或 product_id")
        return self


class PrecheckAfterSaleInput(BaseModel):
    """precheck_after_sale 参数 schema。"""

    order_no: str = Field(description="订单号（SG 开头），必须原样来自用户消息或最近对话，禁止编造")
    after_sale_type: str = Field(
        description="售后类型：REFUND_ONLY（仅退款）/ RETURN_REFUND（退货退款）/ EXCHANGE（换货）",
    )
    items: list[PrecheckAfterSaleItemInput] | None = Field(
        default=None,
        description="可选：要预检的商品行与数量 [{order_item_id?, product_id?, spec?, quantity}]；"
                    "用户没指定商品/数量时不要传（整单类订单会自动整单试算）",
    )

    @field_validator("items", mode="before")
    @classmethod
    def _coerce_items(cls, v):
        if v is None or (isinstance(v, list) and not v):
            return None
        if isinstance(v, dict):
            v = [v]
        if not isinstance(v, list):
            raise ValueError("items 必须是数组")
        if len(v) > 20:
            raise ValueError("items 最多 20 条")
        return v

    @field_validator("order_no", mode="before")
    @classmethod
    def _coerce_order_no(cls, v):
        if v is None:
            raise ValueError("order_no 不能为空")
        s = str(v).strip()
        if not s or len(s) > 64 or not re.fullmatch(r"[A-Za-z0-9_-]+", s):
            raise ValueError("order_no 为空或格式不合法")
        return s

    @field_validator("after_sale_type", mode="before")
    @classmethod
    def _coerce_after_sale_type(cls, v):
        return _normalize_after_sale_type(v)


@tool(args_schema=SearchAfterSalePolicyInput)
async def search_after_sale_policy(query: str) -> str:
    """检索售后政策条款（RAG，只用于解释政策与引用条款，不判定某笔订单是否符合）。

    用户问通用的售后政策/条件/时限（如“多久内可以退”“哪些订单状态能退”“换货支持吗”），
    或没有明确订单号/售后类型、只需解释政策时调用。返回命中条款的 citation/guidance 与 policy_version；
    回答必须引用返回条款，不要把检索不到当作“符合条件”。
    """
    started = monotonic()
    policy_version = None
    embed_ms = None
    milvus_ms = None
    try:
        policy = get_policy()
        policy_version = policy.policy_version
    except PolicyConfigError as e:
        observability.record_policy_rag(
            query=query, policy_version=None, clauses=None, embed_ms=None, milvus_ms=None,
            total_ms=(monotonic() - started) * 1000.0, outcome="error", error=repr(e),
        )
        log.error("tool=search_after_sale_policy 政策加载失败: %r", e)
        return _err_result("upstream_error", "售后政策暂不可用，请稍后再试。")

    embed_started = monotonic()
    try:
        query_emb = await embed_model.aembed_query(query)
    except Exception as e:
        embed_ms = (monotonic() - embed_started) * 1000.0
        observability.record_policy_rag(
            query=query, policy_version=policy_version, clauses=None,
            embed_ms=embed_ms, milvus_ms=None,
            total_ms=(monotonic() - started) * 1000.0, outcome="error", error=repr(e),
        )
        log.error("tool=search_after_sale_policy embedding 失败: %r", e)
        return _err_result("upstream_error", "售后政策检索暂时不可用，请稍后再试。")
    embed_ms = (monotonic() - embed_started) * 1000.0

    milvus_started = monotonic()
    try:
        clauses = await asyncio.to_thread(
            search_policy_clauses, query_emb, policy.policy_version,
            limit=POLICY_RAG_TOP_K, min_score=POLICY_RAG_MIN_SCORE,
        )
    except PolicyIndexError as e:
        milvus_ms = (monotonic() - milvus_started) * 1000.0
        observability.record_policy_rag(
            query=query, policy_version=policy_version, clauses=None,
            embed_ms=embed_ms, milvus_ms=milvus_ms,
            total_ms=(monotonic() - started) * 1000.0, outcome="error", error=repr(e),
        )
        log.error("tool=search_after_sale_policy 检索失败: %r", e)
        return _err_result("upstream_error", "售后政策检索暂时不可用，请稍后再试。")
    except Exception as e:
        milvus_ms = (monotonic() - milvus_started) * 1000.0
        observability.record_policy_rag(
            query=query, policy_version=policy_version, clauses=None,
            embed_ms=embed_ms, milvus_ms=milvus_ms,
            total_ms=(monotonic() - started) * 1000.0, outcome="error", error=repr(e),
        )
        log.exception("tool=search_after_sale_policy 未知异常: %r", e)
        return _err_result("upstream_error", "售后政策检索暂时不可用，请稍后再试。")
    milvus_ms = (monotonic() - milvus_started) * 1000.0

    if not clauses:
        observability.record_policy_rag(
            query=query, policy_version=policy_version, clauses=[],
            embed_ms=embed_ms, milvus_ms=milvus_ms,
            total_ms=(monotonic() - started) * 1000.0, outcome="empty",
        )
        return _err_result("business_error", "暂未检索到对应的售后政策条款，请稍后再试或联系平台人工客服。")
    observability.record_policy_rag(
        query=query, policy_version=policy_version, clauses=clauses,
        embed_ms=embed_ms, milvus_ms=milvus_ms,
        total_ms=(monotonic() - started) * 1000.0, outcome="ok",
    )
    return _ok_result({
        "policy_version": policy.policy_version,
        "query": query,
        "clauses": clauses,
    })


def _explain_java_precheck(policy, support: dict) -> dict:
    """把 Java 规则元数据引擎的权威结论映射为 Python 政策条款解释。

    不重新判定资格：decision/reason_code/matched_rule_id/order_rule_id 全部取自 Java；
    citation/guidance/title 从 Python 政策同 id/reason_code 规则读取（CI 保证两边规则逐条对齐）。
    """
    decision = str(support.get("decision") or "").strip()
    reason_code = str(support.get("reasonCode") or "").strip()
    matched_rule_id = support.get("matchedRuleId") or None
    order_rule_id = support.get("orderRuleId") or None
    java_message = str(support.get("message") or "").strip()

    rules_by_id = {r.id: r for r in policy.rules}
    rules_by_reason = {r.reason_code: r for r in policy.rules}
    rule = None
    if matched_rule_id:
        rule = rules_by_id.get(str(matched_rule_id))
    if rule is None and order_rule_id:
        rule = rules_by_id.get(str(order_rule_id))
    if rule is None:
        rule = rules_by_reason.get(reason_code)
    message = java_message or (rule.message if rule else policy.defaults.message)
    citation = rule.citation if rule else policy.defaults.citation
    guidance = rule.guidance if rule else policy.defaults.guidance
    title = rule.title if (matched_rule_id and rule and rule.id == str(matched_rule_id)) else None
    result = {
        "policy_id": policy.policy_id,
        "policy_version": policy.policy_version,
        "decision": decision,
        "reason_code": reason_code,
        "message": message,
        "citation": citation,
        "guidance": guidance,
        "matched_rule_id": matched_rule_id,
        "matched_rule_title": title,
        "pending_rule_id": None,
        "missing_fields": [],
        "missing_info": [],
        "decision_source": "java_precheck",
    }
    if order_rule_id and not matched_rule_id:
        result["order_policy_rule_id"] = order_rule_id
    return result


@tool(args_schema=PrecheckAfterSaleInput)
async def precheck_after_sale(order_no: str, after_sale_type: str,
                             items: list[PrecheckAfterSaleItemInput] | None = None) -> str:
    """售后资格预检（只读、仅供参考，不创建售后单、不承诺退款结果）。

    用户明确给出订单号并询问“这个订单能不能退/能不能售后/是否符合售后条件”时调用；
    调用 Java /internal/aftersales/precheck 获取规则元数据引擎的权威 decision/reason_code/matched_rule_id，
    同时校验商品行/数量/金额；Python 售后政策只用于补充条款解释/引用/引导，不自行决定资格（旧版 Java 无结论字段时才兼容回退）。
    最终以用户提交售后时的 Java 系统审核为准。
    items 可选：用户明确要退某些商品/数量时传 [{order_item_id?, product_id?, spec?, quantity}]；
    不传时整单类订单由 Java 自动整单试算，已完成普通订单返回可退明细与最大可退金额。
    """
    started = monotonic()
    normalized_type = _normalize_after_sale_type(after_sale_type)
    try:
        policy = get_policy()
    except PolicyConfigError as e:
        observability.record_after_sale_precheck(
            result={}, policy_version=None, duration_s=monotonic() - started, error=True,
        )
        log.error("tool=precheck_after_sale 政策加载失败: %r", e)
        return _err_result("upstream_error", "售后政策暂不可用，请稍后再试。")

    body = {"orderNo": order_no, "afterSaleType": normalized_type}
    normalized_items = []
    for raw in items or []:
        if isinstance(raw, PrecheckAfterSaleItemInput):
            it = raw
        elif isinstance(raw, dict):
            it = PrecheckAfterSaleItemInput.model_validate(raw)
        else:
            observability.record_after_sale_precheck(
                result={}, policy_version=policy.policy_version,
                duration_s=monotonic() - started, error=True,
            )
            return _err_result("business_error", "商品行参数格式不正确，请核对后再试。")
        row = {"quantity": it.quantity}
        if it.order_item_id is not None:
            row["orderItemId"] = it.order_item_id
        if it.product_id is not None:
            row["productId"] = it.product_id
        if it.spec:
            row["spec"] = it.spec
        normalized_items.append(row)
    if normalized_items:
        body["items"] = normalized_items
    # 所有售后类型（包括 EXCHANGE）都走 Java 预检：Java 规则元数据引擎给出权威 decision，
    # Python 不再用本地事实/规则自行决定 EXCHANGE 或其他订单级资格。
    data, err = await _internal_json_request(
        "POST", "/internal/aftersales/precheck", tool="precheck_after_sale", json_body=body,
    )
    if err:
        observability.record_after_sale_precheck(
            result={}, policy_version=policy.policy_version,
            duration_s=monotonic() - started, error=True,
        )
        return _service_error("precheck_after_sale", err, "订单查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict) or data.get("status") is None:
        observability.record_after_sale_precheck(
            result={}, policy_version=policy.policy_version,
            duration_s=monotonic() - started, error=True,
        )
        log.error("tool=precheck_after_sale 预检支撑响应契约异常 data_type=%s keys=%s",
                  type(data).__name__, list(data)[:10] if isinstance(data, dict) else None)
        return _err_result("upstream_error", "订单查询暂时不可用，请稍后再试。")
    support = data
    java_version = support.get("policyVersion")
    if java_version and str(java_version).strip() != policy.policy_version:
        observability.record_after_sale_precheck(
            result={}, policy_version=policy.policy_version,
            duration_s=monotonic() - started, error=True,
        )
        log.error("tool=precheck_after_sale 政策版本不一致 java=%s python=%s",
                  java_version, policy.policy_version)
        return _err_result("upstream_error", "售后政策版本不一致，请稍后再试。")

    try:
        facts = build_facts(data, normalized_type, policy)
        local_result = evaluate_policy(policy, facts)
    except PolicyNotEffectiveError as e:
        observability.record_after_sale_precheck(
            result={}, policy_version=policy.policy_version,
            duration_s=monotonic() - started, error=True,
        )
        log.error("tool=precheck_after_sale 政策未生效/已过期: %r", e)
        return _err_result("upstream_error", "售后政策暂不可用，请稍后再试。")
    except PolicyConfigError as e:
        observability.record_after_sale_precheck(
            result={}, policy_version=policy.policy_version,
            duration_s=monotonic() - started, error=True,
        )
        log.error("tool=precheck_after_sale 政策配置异常: %r", e)
        return _err_result("upstream_error", "售后政策暂不可用，请稍后再试。")
    except Exception as e:
        observability.record_after_sale_precheck(
            result={}, policy_version=policy.policy_version,
            duration_s=monotonic() - started, error=True,
        )
        log.exception("tool=precheck_after_sale 判定异常: %r", e)
        return _err_result("upstream_error", "售后预检暂时不可用，请稍后再试。")

    java_decision = str(support.get("decision") or "").strip()
    java_reason = str(support.get("reasonCode") or "").strip()
    if java_decision in ("eligible", "ineligible", "manual_review") and java_reason:
        # Java 预检是资格权威；Python 只查政策条款做 citation/guidance/message 解释
        result = _explain_java_precheck(policy, support)
    else:
        # 旧版 Java 未返回 decision/reasonCode 时兼容回退；新版本 Java 不会走到这里
        result = dict(local_result)
        result["decision_source"] = "python_policy_fallback"
        if support.get("decision") or support.get("reasonCode"):
            log.warning("tool=precheck_after_sale Java 预检结论字段不完整，回退 Python 政策判定")

    items_valid = support.get("itemsValid")
    # 兼容旧 Java：订单级 eligible 但 Java 商品行校验失败时，仍以 Java 商品行权威校验为准
    if result.get("decision") == "eligible" and items_valid is False:
        order_rule_id = result.get("matched_rule_id")
        err_message = support.get("itemErrorMessage") or "售后商品不在订单中或数量不合法"
        result.update({
            "decision": "ineligible",
            "reason_code": "AFTER_SALE_ITEM_INVALID",
            "message": err_message,
            "matched_rule_id": None,
            "matched_rule_title": None,
            "order_policy_rule_id": order_rule_id,
        })
    result.update({
        "items": support.get("items") or [],
        "items_provided": bool(support.get("itemsProvided")),
        "items_valid": items_valid,
        "item_error_code": support.get("itemErrorCode"),
        "item_error_message": support.get("itemErrorMessage"),
        "full_order_required": bool(support.get("fullOrderRequired")),
        "full_order_auto_selected": bool(support.get("fullOrderAutoSelected")),
        "apply_amount": support.get("applyAmount"),
        "max_refund_amount": support.get("maxRefundAmount"),
    })

    hours = facts.get("hours_since_receive")
    facts_used = {
        "order_no": data.get("orderNo") or order_no,
        "order_status": data.get("status"),
        "order_type": data.get("orderType"),
        "receive_time": data.get("receiveTime"),
        "paid_at": data.get("paidAt"),
        "after_sale_active": bool(data.get("afterSaleActive")),
        "hours_since_receive": None if hours is None else round(float(hours), 3),
        "after_sale_type": normalized_type,
        "items_requested": len(items or []),
    }
    # 面向 LLM/用户的输出用 missing_info（中文信息项）；missing_fields 仅内部诊断，不进入工具结果/证据
    payload = {k: v for k, v in result.items() if k != "missing_fields"}
    payload["missing_info"] = list(result.get("missing_info") or [])
    payload["facts_used"] = facts_used
    missing_fields = list(result.get("missing_fields") or [])
    observability.record_after_sale_precheck(
        result=result, policy_version=policy.policy_version,
        duration_s=monotonic() - started, missing_fields=missing_fields,
    )
    log.info(
        "tool=precheck_after_sale order_no=%s type=%s policy_version=%s decision=%s "
        "reason_code=%s rule=%s items_valid=%s missing=%s",
        order_no, normalized_type, policy.policy_version, result.get("decision"),
        result.get("reason_code"), result.get("matched_rule_id"),
        result.get("items_valid"), missing_fields,
    )
    return _ok_result(payload)


class ListMyAfterSalesInput(BaseModel):
    """list_my_after_sales 的参数 schema。"""

    status: str = Field(
        default="all",
        description="售后单状态过滤：all（全部）/PENDING_REVIEW（待审核）/APPROVED（退货待寄回）/RETURNING（退货中）/COMPLETED（已完成）/REJECTED（已拒绝）/CANCELLED（已取消）",
    )
    order_no: str | None = Field(
        default=None,
        description="可选，按订单号过滤（SG 开头订单号，必须原样来自用户消息或最近对话，禁止编造）",
    )
    page: int = Field(default=1, description="页码，从 1 开始；小于 1 归一为 1")
    size: int = Field(default=5, description="每页条数，默认 5，最大 20（超过按 20 截断）")

    @field_validator("status", mode="before")
    @classmethod
    def _coerce_status(cls, v):
        return _normalize_after_sale_status(v)

    @field_validator("order_no", mode="before")
    @classmethod
    def _coerce_order_no(cls, v):
        if v is None or (isinstance(v, str) and not v.strip()):
            return None
        s = str(v).strip()
        if len(s) > 64 or not re.fullmatch(r"[A-Za-z0-9_-]+", s):
            raise ValueError("order_no 格式不合法")
        return s

    @field_validator("page", mode="before")
    @classmethod
    def _coerce_page(cls, v):
        return _clamp_page(v)

    @field_validator("size", mode="before")
    @classmethod
    def _coerce_size(cls, v):
        return _clamp_size(v, default=5, maximum=20)


class GetAfterSaleDetailInput(BaseModel):
    """get_after_sale_detail 的参数 schema。"""

    ticket_no: str = Field(
        description="售后单号（AS 开头），必须原样来自用户消息或最近对话，禁止编造",
    )

    @field_validator("ticket_no", mode="before")
    @classmethod
    def _coerce_ticket_no(cls, v):
        if v is None:
            raise ValueError("ticket_no 不能为空")
        s = str(v).strip()
        if not s or len(s) > 64 or not re.fullmatch(r"[A-Za-z0-9_-]+", s):
            raise ValueError("ticket_no 不能为空或格式不合法")
        return s


@tool(args_schema=ListMyAfterSalesInput)
async def list_my_after_sales(status: str = "all", order_no: str | None = None,
                             page: int = 1, size: int = 5) -> str:
    """查询当前登录用户的售后单列表（只读，状态以 Java 售后系统为准）。

    用户问“我的售后/退款到哪了/退货审核通过了吗/售后进度/有哪些售后单”时调用；
    可按状态筛选，也可按订单号过滤（订单号必须来自用户消息或最近对话，禁止编造）；
    分页从 1 开始，size 最大 20。只能查当前用户自己的售后单。
    """
    params = {"status": status, "page": page, "size": size}
    if order_no:
        params["orderNo"] = order_no
    data, err = await _internal_json_request(
        "GET", "/internal/aftersales", tool="list_my_after_sales", params=params,
    )
    if err:
        return _service_error("list_my_after_sales", err, "售后记录查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict) or not isinstance(data.get("items"), list):
        log.error("tool=list_my_after_sales 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "售后记录查询暂时不可用，请稍后再试。")
    return _ok_result(data)


@tool(args_schema=GetAfterSaleDetailInput)
async def get_after_sale_detail(ticket_no: str) -> str:
    """按售后单号查询当前用户的一张售后单详情（只读，状态以 Java 售后系统为准）。

    只有当用户消息或最近对话里明确出现售后单号（AS 开头）时才调用；禁止编造售后单号。
    用户只说“我的售后/退款进度”而没给售后单号时，应调用 list_my_after_sales。
    返回售后状态、类型、金额、审核备注、退货物流等售后单事实；不创建/审核/取消售后单。
    """
    data, err = await _internal_json_request(
        "GET", f"/internal/aftersales/{quote(ticket_no, safe='')}", tool="get_after_sale_detail",
    )
    if err:
        return _service_error("get_after_sale_detail", err, "售后详情查询暂时不可用，请稍后再试。")
    if not isinstance(data, dict):
        log.error("tool=get_after_sale_detail 响应契约异常 data_type=%s", type(data).__name__)
        return _err_result("upstream_error", "售后详情查询暂时不可用，请稍后再试。")
    return _ok_result(data)
