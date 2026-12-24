# app/graph1/intent.py 或 node.py 同文件
from typing import Literal
from pydantic import BaseModel, Field


class ProfilePreference(BaseModel):
    """用户明确表达的长期偏好候选（属性开放，由 parser 根据用户输入动态归纳；最终经 Java 校验落库）。"""
    attribute: str = Field(
        default="",
        description="开放属性 key：由你根据用户语义归纳为稳定的 snake_case 英文 key，例如 pet/allergy/favorite_color/name；不设固定枚举。缺省时可留空，由服务端根据 label 兜底。",
    )
    attribute_label: str = Field(
        default="",
        description="属性的自然中文展示标签，例如 宠物/过敏源/喜欢的颜色/称呼；与 attribute 对应。",
    )
    value: str = Field(default="", description="用户明确表达的属性值，用自然中文，不超过 200 字")
    confidence: float = Field(default=0.8)
    evidence: str = Field(default="", description="必须逐字引用用户原话片段；不是用户亲口说的不要抽")
    cardinality: str = Field(
        default="multi",
        description="single=单值属性（最新值覆盖旧值，如姓名、喜欢的颜色）；multi=多值属性（如爱好、宠物、忌口）",
    )


class IntentConstraints(BaseModel):
    category: str | None = Field(default=None, description="必须是商品库 40 个品类之一；无法确定填 null")
    price_min: float | None = Field(default=None, description="用户最低预算/价格，单位元")
    price_max: float | None = Field(default=None, description="用户最高预算/价格，单位元")
    scene: str | None = None          # 使用场景：办公/送礼/运动等
    attributes: list[str] = Field(default_factory=list)  # 尺码/颜色/容量/口味等
    brand: str | None = None
    recipient: str | None = None      # 送女朋友/送长辈等


class IntentReference(BaseModel):
    text: str                         # 原话指代："刚才那个""第二个"
    product_ids: list[int] = Field(default_factory=list)  # 只能来自 focus
    ambiguous: bool = False


class IntentClarification(BaseModel):
    needed: bool = False
    question: str | None = None
    missing: list[str] = Field(default_factory=list)


class Intent(BaseModel):
    goal: Literal[
        "search", "detail", "review", "compare", "followup", "chitchat", "other",
        "order", "coupon", "preview", "cart", "favorite", "address", "after_sale",
    ]
    normalized_query: str = ""        # 语义化 query：去口语/补代词/去掉价格数字
    constraints: IntentConstraints = Field(default_factory=IntentConstraints)
    explicit_preferences: list[ProfilePreference] = Field(default_factory=list)
    references: list[IntentReference] = Field(default_factory=list)
    clarification: IntentClarification = Field(default_factory=IntentClarification)
    confidence: float = 0.0