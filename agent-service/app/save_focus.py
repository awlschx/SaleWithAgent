# -*- coding: utf-8 -*-
"""会话焦点（focus）：把"用户实际看到的东西"记成结构化状态，供下一轮解析指代。

旧口径（以及它带来的三个问题）：
  1. 从 ToolMessage 取 id：工具返回 20 条，用户只看得到回复里列出的那几条，
     focus 却记了全部 → 用户没见过的 id 也能被"第 7 个"指到，`_allowed_ids` 形同虚设；
  2. `prev = current` 写在**每个** search_products 上：多路并行检索时
     （送礼物 → 口红/面霜/零食三路），prev 会被轮转多次，用户说的"上一次展示"
     其实是"上一个工具调用"，而且 current 只剩最后一路，用户明明看到了三组；
  3. 详情/评价工具只要模型传了 id 就记 last_mentioned_id：模型幻觉出来的 id 也会落库。

新口径：
  - 焦点只记**用户可见且真实存在**的 id。以本轮最终回复为准（那才是用户看到的内容），
    回复里的 id 再与本轮工具返回的 id 取交集 —— 回复里编出来的 id 不记；
  - 并行多路合并成一条展示序列，按回复里的出现顺序去重；prev 一轮只轮转一次；
  - last_mentioned_id 只接受 current/prev 里出现过的 id（用户确实见过）；
  - 写入用 Redis CAS（last_turn_id 大的赢），防止并发请求里旧轮次覆盖新轮次。
"""
import copy
import json
import re
import time

from langchain_core.messages import AIMessage, HumanMessage, ToolMessage

from app.logging import log

# 焦点存活时间：半小时没有新消息就自然过期，和 chat.py 原来的 ex=1800 保持一致
TTL_SECONDS = 1800

# 用户可见的商品行：id｜名称｜价格元
LINE_RE = re.compile(r"^(\d+)｜([^｜]+)｜([\d.]+)元")
# 回复格式写残时的次选：只认 id 特征明确的写法，不猜裸数字（价格/货号会误伤）
ID_PIPE_RE = re.compile(r"(\d+)\s*｜")
ID_KV_RE = re.compile(r"\bid\s*[=:：]\s*(\d+)", re.I)
# 没调工具却在"报商品数据"的特征：带价格的项目符号行（≥2 条才算列表，避免把"预算 200 元"误判）
CLAIM_BULLET_RE = re.compile(r"^\s*[-*•·]\s*\S.*?\d+(?:\.\d+)?\s*元", re.M)

DETAIL_TOOLS = ("get_product_detail", "get_reviews", "get_review_summary", "get_product_reviews")


def now_ts() -> int:
    return int(time.time() * 1000)      # 毫秒


def parse_items(text: str) -> list[dict]:
    """解析"id｜名称｜价格元"行。工具结果和最终回复共用同一套格式。"""
    if not isinstance(text, str):
        return []
    items = []
    for line in text.splitlines():
        m = LINE_RE.match(line.strip())
        if m:
            items.append({"id": int(m.group(1)), "name": m.group(2).strip(), "price": float(m.group(3))})
    return items


def _as_text(content) -> str:
    if isinstance(content, str):
        return content
    if isinstance(content, list):           # 某些模型/版本把 content 拆成 block 列表
        parts = []
        for block in content:
            parts.append(str(block.get("text", "")) if isinstance(block, dict) else str(block))
        return "".join(parts)
    return ""


def _turn_start(msgs) -> int:
    """本轮起点：最后一条 HumanMessage。没有历史时从 0 开始（别让 max() 炸空序列）。"""
    return max((i for i, m in enumerate(msgs) if isinstance(m, HumanMessage)), default=0)


def _tool_results(turn) -> list[tuple]:
    """本轮的工具结果：(工具名, 参数, ToolMessage)，顺序即调用返回顺序。报错的不算。"""
    pending = {}
    out = []
    for m in turn:
        if isinstance(m, AIMessage):
            for tc in m.tool_calls or []:
                pending[tc["id"]] = (tc["name"], tc["args"])
        elif isinstance(m, ToolMessage):
            name, args = pending.get(m.tool_call_id, (m.name, {}))
            if getattr(m, "status", "success") == "error":
                continue                    # 工具报错，别写进焦点
            out.append((name, args, m))
    return out


def turn_tool_results(msgs):
    """兼容旧调用：内部按本轮切片。"""
    return _tool_results(msgs[_turn_start(msgs):])


def _reply_text(turn) -> str:
    """本轮最终回复：用户看到的就是它（chat.py 返回的也是 messages[-1]）。

    优先取最后一条有正文的 AI 消息；只有 tool_calls、正文为空的中间消息跳过。
    """
    for m in reversed(turn):
        if isinstance(m, AIMessage):
            text = _as_text(m.content)
            if text.strip():
                return text
    return ""


def _dedupe(items: list[dict]) -> list[dict]:
    out, seen = [], set()
    for it in items:
        if it["id"] in seen:
            continue
        seen.add(it["id"])
        out.append(it)
    return out


def _tool_search_items(turn) -> list[dict]:
    """本轮所有 search_products 返回的商品，按工具顺序合并去重（并行多路都算）。"""
    items = []
    for name, _args, tm in _tool_results(turn):
        if name != "search_products":
            continue
        items.extend(tm.artifact or parse_items(tm.content))
    return _dedupe(items)


def _shown_items(reply: str, tool_items: list[dict]) -> list[dict]:
    """从最终回复里取"用户真的看到了、且工具里真实存在"的商品，保持展示顺序。"""
    if not reply or not tool_items:
        return []
    real = {it["id"]: it for it in tool_items}

    # ① 标准格式行
    picked = _dedupe([it for it in parse_items(reply) if it["id"] in real])
    if picked:
        return picked

    # ② 格式写残（少了价格/名称）：只认 id｜ 或 id= 这类强特征，不猜裸数字
    ids = [int(x) for x in ID_PIPE_RE.findall(reply)]
    ids += [int(x) for x in ID_KV_RE.findall(reply)]
    out, seen = [], set()
    for pid in ids:
        if pid in real and pid not in seen:
            seen.add(pid)
            out.append(real[pid])
    return out


def _visible_ids(focus: dict) -> set[int]:
    """用户见过的 id：当前展示 ∪ 上一次展示。"""
    ids = set()
    for key in ("current", "prev"):
        for it in ((focus.get(key) or {}).get("items") or []):
            try:
                ids.add(int(it["id"]))
            except (KeyError, TypeError, ValueError):
                continue
    return ids


_CONSTRAINT_KEYS = ("price_min", "price_max", "category", "scene", "brand", "recipient", "attributes")


def _merge_constraints(old_constraints: dict | None, new_constraints: dict | None) -> dict:
    """合并会话约束：新值覆盖旧值；attributes 去重合并；空值不覆盖旧约束。"""
    merged = copy.deepcopy(old_constraints) if isinstance(old_constraints, dict) else {}
    if not isinstance(new_constraints, dict):
        return {k: v for k, v in merged.items() if k in _CONSTRAINT_KEYS and v not in (None, "", [])}
    for key in ("price_min", "price_max", "category", "scene", "brand", "recipient"):
        val = new_constraints.get(key)
        if val is not None and str(val).strip() != "":
            merged[key] = val.strip() if isinstance(val, str) else val
    attrs = new_constraints.get("attributes")
    if isinstance(attrs, list):
        existing = merged.get("attributes") if isinstance(merged.get("attributes"), list) else []
        combined = []
        for item in [*existing, *attrs]:
            text = str(item or "").strip()
            if text and text not in combined:
                combined.append(text)
        if combined:
            merged["attributes"] = combined[:12]
    return {k: v for k, v in merged.items() if k in _CONSTRAINT_KEYS and v not in (None, "", [])}


def merge_constraints(old_constraints: dict | None, new_constraints: dict | None) -> dict:
    """公开约束合并入口：finalize 落盘与 planner/responder 当前轮提示共用同一规则。"""
    return _merge_constraints(old_constraints, new_constraints)


def derive_focus(old: dict | None, msgs, turn_id: int | None,
                 constraints: dict | None = None) -> dict:
    """推导本轮之后的焦点。幂等：同一 turn_id 重复调用直接返回旧值。

    constraints：本轮 parser 抽取的会话约束；与旧 focus.constraints 合并（新值覆盖、attributes 合并）。
    """
    old = old or {}
    if turn_id is not None and old.get("last_turn_id") == turn_id:
        return old                               # 幂等：这一轮应用过

    new = copy.deepcopy(old)
    if constraints is not None:
        merged_constraints = _merge_constraints(old.get("constraints"), constraints)
        if merged_constraints:
            new["constraints"] = merged_constraints
        else:
            new.pop("constraints", None)
    turn = msgs[_turn_start(msgs):]
    tool_items = _tool_search_items(turn)
    reply = _reply_text(turn)

    if tool_items:
        shown = _shown_items(reply, tool_items)
        if shown:
            new["prev"] = copy.deepcopy(old.get("current"))   # 一轮只轮转一次
            new["current"] = {"items": shown, "turn_id": turn_id}
            if len(shown) != len(tool_items):
                log.info("focus 本轮展示 %d / 工具返回 %d，只记用户看到的",
                         len(shown), len(tool_items))
        else:
            # 有检索但回复没列商品（典型："该方向暂无合适商品"）：不覆盖上一轮展示
            log.warning("focus 本轮有检索但回复没列商品，保留旧 current（tool=%d reply=%r）",
                        len(tool_items), reply[:60])

    # 详情/口碑工具：只接受用户见过的 id，幻觉 id 一律不记
    visible = _visible_ids(new)
    for name, args, _tm in _tool_results(turn):
        if name not in DETAIL_TOOLS:
            continue
        try:
            pid = int(args.get("product_id"))
        except (TypeError, ValueError):
            continue                             # 没传/传的是商品名：由工具侧追问，焦点不猜
        if pid in visible:
            new["last_mentioned_id"] = pid
            new["last_mentioned_at"] = now_ts()
        else:
            log.warning("focus 忽略用户未见过的 id=%s（工具=%s）", pid, name)

    new["last_turn_id"] = turn_id
    return new


_SKU_SUFFIX_RE = re.compile(r"\s*\d{3,4}$")
_PIPE_ID_RE = re.compile(r"^\s*[-*•·]?\s*(\d+)\s*｜")


def _claims_from_text(text) -> list[dict]:
    """从一段回复里提取商品声明：严格商品行 + 宽松 id 形式（id=123 / 123｜名…），
    主要用于解析历史 assistant 回复——旧回复不一定是严格格式，但用户确实看过。"""
    if not isinstance(text, str) or not text:
        return []
    out = parse_items(text)
    for line in text.splitlines():
        id_kv = ID_KV_RE.search(line)
        pipe = _PIPE_ID_RE.match(line)
        if id_kv:
            pid = int(id_kv.group(1))
        elif pipe:
            pid = int(pipe.group(1))
        else:
            continue
        pm = re.search(r"(\d+(?:\.\d+)?)\s*元", line)
        price = float(pm.group(1)) if pm else None
        name = ""
        if pipe:
            rest = line[pipe.end():]
            name = re.split(r"[｜|（(，,]", rest, 1)[0].strip()
        elif id_kv:
            name = line[:id_kv.start()].strip(" -•·*（(，,：:｜|")
        out.append({"id": pid, "name": name, "price": price})
    return out


def _style_name(name) -> str:
    """去掉商品名末尾的 SKU 编号，便于和模型回复里的简称比对。"""
    return _SKU_SUFFIX_RE.sub("", str(name or "").strip()).strip()


def _price_of(value):
    try:
        return float(value) if value is not None else None
    except (TypeError, ValueError):
        return None


def _add_known(known: dict, pid, name, price) -> None:
    try:
        pid = int(pid)
    except (TypeError, ValueError):
        return
    ref = known.get(pid)
    nm = str(name or "")
    p = _price_of(price)
    if ref is None:
        known[pid] = {"name": nm, "price": p}
        return
    if not ref.get("name") and nm:
        ref["name"] = nm
    if ref.get("price") is None and p is not None:
        ref["price"] = p


def known_products(msgs, focus) -> dict[int, dict]:
    """本轮回复可以引用的真实商品快照（判定"有无编造"的基准）。

    来源：① 本轮工具结果；② 焦点 current/prev（用户最近看过且已与工具结果对过）；
    ③ 历史 assistant 回复里展示过的商品行（用户此前看到过，允许复述）。
    注意：正在被校验的最终回复本身（msgs[-1]）不能算来源。
    """
    known: dict[int, dict] = {}
    for key in ("current", "prev"):
        for it in ((focus or {}).get(key) or {}).get("items") or []:
            _add_known(known, it.get("id"), it.get("name"), it.get("price"))
    for name, _args, tm in turn_tool_results(msgs):
        if name != "search_products":
            continue
        for it in (tm.artifact or parse_items(tm.content) or []):
            _add_known(known, it.get("id"), it.get("name"), it.get("price"))
    for m in msgs[:-1]:
        if isinstance(m, AIMessage):
            for it in _claims_from_text(_as_text(m.content)):
                _add_known(known, it.get("id"), it.get("name"), it.get("price"))
    return known


def product_claims(text: str) -> list[str]:
    """回复里"在报商品数据"的特征。用于定位需要做溯源校验的片段。

    只收强特征：严格商品行、id=123、成列表的带价格行。
    不做"出现任何数字就算"——价格/预算数字单独出现会误伤正常的追问。
    """
    if not isinstance(text, str) or not text:
        return []
    hits = []
    if parse_items(text):
        hits.append("product_lines")
    if ID_KV_RE.search(text):
        hits.append("id_kv")
    if len(CLAIM_BULLET_RE.findall(text)) >= 2:
        hits.append("bullet_list")
    return hits


def ungrounded_claims(reply: str, known: dict[int, dict]) -> list[str]:
    """返回无法溯源的声明；空列表 = 可以放行。

    规则：提到的商品 id 必须在 known 里；严格商品行的价格必须与 known 一致；
    不带 id 的价目列表必须能对上 known 里的商品名或价格（防"凭想象列价格"）。
    """
    if not isinstance(reply, str) or not reply.strip():
        return []
    problems: list[str] = []
    seen_ids: set[int] = set()

    for it in parse_items(reply):
        pid = int(it["id"])
        seen_ids.add(pid)
        ref = known.get(pid)
        if ref is None:
            problems.append(f"unknown_id:{pid}")
            continue
        ref_price = ref.get("price")
        claim_price = _price_of(it.get("price"))
        if ref_price is not None and claim_price is not None and abs(claim_price - ref_price) > 0.005:
            problems.append(f"price_mismatch:{pid}")

    for tok in ID_KV_RE.findall(reply):
        pid = int(tok)
        seen_ids.add(pid)
        if pid not in known:
            problems.append(f"unknown_id:{pid}")

    if not seen_ids:
        bullets = CLAIM_BULLET_RE.findall(reply)
        if len(bullets) >= 2:
            style_names = {_style_name(v.get("name")) for v in known.values() if v.get("name")}
            known_prices = {round(v["price"], 2) for v in known.values() if v.get("price") is not None}
            for line in bullets:
                name_ok = any(nm and nm in line for nm in style_names)
                line_prices = {round(float(x), 2) for x in re.findall(r"(\d+(?:\.\d+)?)\s*元", line)}
                price_ok = bool(line_prices & known_prices)
                if not (name_ok or price_ok):
                    problems.append("ungrounded_price_list")
                    break
    return sorted(set(problems))


def fabrication_problems(response, focus: dict | None = None) -> list[str]:
    """返回无法溯源的声明列表；空 = 合法。日志用来看具体是哪个 id/价格对不上。"""
    msgs = response["messages"]
    final_text = _as_text(msgs[-1].content)
    if not product_claims(final_text):
        return []
    known = known_products(msgs, focus)
    return ungrounded_claims(final_text, known)


def is_fabricated(response, focus: dict | None = None) -> bool:
    """回复里的商品数据能否溯源到已知事实（本轮工具结果/焦点/历史展示）。

    不再要求"必须本轮调工具"：用户重复问同一件事、或追问已展示过的商品时，
    模型可以引用上下文里的真实商品作答；只有对不上任何来源的 id/价格才算编造。
    """
    return bool(fabrication_problems(response, focus))


def retry_reason(response, buying_intent: bool, focus: dict | None = None) -> str:
    """空串 = 不用重试；否则返回原因（写日志用）。

    两种触发：
      ungrounded_claims  回复里的商品数据对不上任何已知道来源（最严重）
      tool_miss          有购买/检索意图却一个工具都没调（可能只是引用上下文的合法回答）
    """
    if is_fabricated(response, focus):
        return "ungrounded_claims"
    if turn_tool_results(response["messages"]):
        return ""
    return "tool_miss" if buying_intent else ""


# 写入：只有 last_turn_id 不小于存量时才落盘（同轮重写允许，旧轮覆盖新轮拒绝）
_CAS_LUA = """
local cur = redis.call('GET', KEYS[1])
if cur then
  local ok, val = pcall(cjson.decode, cur)
  if ok and type(val) == 'table' then
    local prev = tonumber(val['last_turn_id'])
    local mine = tonumber(ARGV[2])
    if prev and mine and prev > mine then
      return 0
    end
  end
end
redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[3]))
return 1
"""


async def save_focus(redis, key: str, focus: dict, ttl: int = TTL_SECONDS) -> bool:
    """原子写入焦点，**永不抛异常**。

    返回：
        True  写入成功（CAS 或降级 SET）
        False 被更晚的轮次拒绝，或 Redis 不可用
    """
    payload = json.dumps(focus, ensure_ascii=False)
    turn_id = focus.get("last_turn_id") or 0
    try:
        ok = await redis.eval(_CAS_LUA, 1, key, payload, str(turn_id), str(ttl))
        return bool(ok)
    except Exception as e:
        # 脚本不可用（老版本/被禁）不能阻断主链路：退化成普通写入，但留痕
        log.warning("focus CAS 写入失败，退化为普通 SET：%r", e)

    try:
        await redis.set(key, payload, ex=ttl)
        return True
    except Exception as e:
        # 缓存写失败只丢焦点，不能让整轮回复 500（redis_client 口径：不许拖垮主链路）
        log.error("focus 普通 SET 也失败，本轮焦点未落盘：%r", e)
        return False
