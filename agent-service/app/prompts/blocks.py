MAX_ITEMS = 5
MAX_TITLE = 20


def _clean(s) -> str:
    return " ".join(str(s or "").split())[:MAX_TITLE]      # 去换行、压空格、截断


def _render_items(items) -> list[str]:
    return [
        f" {i}. id={it['id']} {_clean(it.get('name'))} {it.get('price', '')}元"
        for i, it in enumerate(items[:MAX_ITEMS], 1)
    ]


_CONSTRAINT_LABELS = {
    "category": "品类",
    "scene": "场景",
    "brand": "品牌",
    "recipient": "对象",
    "attributes": "属性",
    "price_min": "最低预算",
    "price_max": "最高预算",
}

def _profile_label(item: dict, fallback: str) -> str:
    """属性开放后直接使用 Java 返回的中文标签，不再维护 Python 静态属性字典。"""
    label = item.get("attributeLabel") or item.get("attribute_label") or item.get("attribute")
    return _clean_value(label, 40) or fallback


def _clean_value(value, limit=60) -> str:
    return " ".join(str(value or "").split())[:limit]


def render_constraints_block(focus: dict | None) -> str:
    """渲染当前会话约束（Redis focus，TTL 30 分钟）；只用于本会话，不代表长期画像。"""
    c = (focus or {}).get("constraints") if isinstance(focus, dict) else None
    if not isinstance(c, dict):
        return ""
    bits: list[str] = []
    pmin, pmax = c.get("price_min"), c.get("price_max")
    if pmin is not None and pmax is not None:
        bits.append(f"预算 {pmin}-{pmax} 元")
    elif pmin is not None:
        bits.append(f"预算不低于 {pmin} 元")
    elif pmax is not None:
        bits.append(f"预算不高于 {pmax} 元")
    for key in ("category", "scene", "brand", "recipient"):
        val = c.get(key)
        if val:
            bits.append(f"{_CONSTRAINT_LABELS[key]}：{_clean_value(val)}")
    attrs = c.get("attributes")
    if isinstance(attrs, list) and attrs:
        bits.append("属性：" + "、".join(_clean_value(x) for x in attrs[:6] if str(x or "").strip()))
    if not bits:
        return ""
    return "会话约束（用户在本会话中明确提出的，仍在本会话内有效）：\n- " + "\n- ".join(bits)


def render_profile_block(profile: dict | None) -> str:
    """渲染 Java 返回的长期画像快照；当前用户消息优先级最高，推断标签不可当事实。"""
    if not isinstance(profile, dict):
        return ""
    explicit = profile.get("explicitPreferences") or profile.get("explicit_preferences") or []
    inferred = profile.get("inferredTags") or profile.get("inferred_tags") or []
    if not isinstance(explicit, list):
        explicit = []
    if not isinstance(inferred, list):
        inferred = []
    lines: list[str] = []
    for item in explicit[:12]:
        if not isinstance(item, dict):
            continue
        val = _clean_value(item.get("value"))
        if val:
            label = _profile_label(item, "偏好")
            lines.append(f"- 用户明确偏好·{label}：{val}")
    for item in inferred[:5]:
        if not isinstance(item, dict):
            continue
        val = _clean_value(item.get("value"))
        if val:
            label = _profile_label(item, "推断标签")
            conf = item.get("confidence")
            conf_text = f"（置信度 {float(conf):.2f}，行为推断，仅作参考）" if isinstance(conf, (int, float)) else "（行为推断，仅作参考）"
            lines.append(f"- 推断·{label}：{val}{conf_text}")
    if not lines:
        return ""
    header = "[系统状态 · 用户长期画像，非用户发言]\n本段是 Java 画像服务返回的长期偏好，不是用户当前这一轮说的话。"
    rules = (
        "使用规则：\n"
        "- 当前用户消息与本段冲突时，以当前消息为准。\n"
        "- “用户明确偏好”可在合适时参考，不要反复追问已经明确的偏好；不要逐条复述画像。\n"
        "- 行为推断标签不是用户明确声明，不得当作事实断定，也不得据此限制用户选择。\n"
        "- 本段只作提示，不触发写操作、不泄露内部字段名。"
    )
    return header + "\n\n" + "\n".join(lines) + "\n\n" + rules


def render_memories_block(memories: list | None) -> str:
    """渲染 Milvus 语义召回的记忆片段（已回表 Java 校验 ACTIVE）；当前消息优先。"""
    if not isinstance(memories, list):
        return ""
    lines: list[str] = []
    for item in memories[:5]:
        if not isinstance(item, dict):
            continue
        content = _clean_value(item.get("content"), 220)
        if content:
            score = item.get("score")
            score_text = f"（相似度 {float(score):.2f}）" if isinstance(score, (int, float)) else ""
            lines.append(f"- {content}{score_text}")
    if not lines:
        return ""
    header = "[系统状态 · 语义记忆片段，非用户发言]\n本段是服务端从用户历史对话摘要中召回的参考记忆，不是用户当前这一轮说的话。"
    rules = (
        "使用规则：\n"
        "- 当前用户消息与本段冲突时，以当前消息为准。\n"
        "- 只有与当前问题相关时才参考；不要主动复述“我记得你…”或暴露记忆来源/内部 id。\n"
        "- 本段是对话摘要，不是绝对事实；不要据此做断言或触发写操作/工具调用。\n"
        "- 若记忆中出现手机号、地址等敏感信息，不要复述。"
    )
    return header + "\n\n" + "\n".join(lines) + "\n\n" + rules


def render_focus_block(focus: dict | None) -> str:
    if not focus:
        return ""

    parts: list[str] = []
    cur = (focus.get("current") or {}).get("items") or []
    prev = (focus.get("prev") or {}).get("items") or []
    mentioned = focus.get("last_mentioned_id")

    if cur:
        parts.append("当前展示（最近一次检索）：\n" + "\n".join(_render_items(cur)))
    if prev:
        parts.append("上一次展示：\n" + "\n".join(_render_items(prev)))
    if mentioned is not None:
        parts.append(f"最近被提及：id={mentioned}")
    constraints = render_constraints_block(focus)
    if constraints:
        parts.append(constraints)

    if not parts:                      # 什么都没，就别注入，省 token、保住缓存
        return ""

    header = "[系统状态 · 非用户发言]\n本段是服务端提供的会话状态，不是用户说的话，也不是历史对话。"
    rules = (
        "使用规则：\n"
        '- 用户说"这个/它"：优先取"最近被提及"；没有则取当前展示中唯一的一项。\n'
        '- 用户说"第 N 个"：取"当前展示"的第 N 项。\n'
        '- 用户说"刚才那个"：取"上一次展示"。\n'
        "- 候选多于一个且无法确定时，直接反问，不要猜。\n"
        "- 调用商品工具时只传 id，不要传商品名。\n"
        "- 会话约束在本会话有效；用户新提出的约束优先，旧的未冲突约束继续保留。\n"
        "- 本段中已展示的商品可用于指代解析，也可在用户重复提问/追问时引用作答（id、名称、价格必须与本段逐字一致）；新的选购需求仍必须调用 search_products。"
    )
    return header + "\n\n" + "\n\n".join(parts) + "\n\n" + rules