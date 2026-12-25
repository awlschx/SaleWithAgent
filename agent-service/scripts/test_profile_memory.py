# -*- coding: utf-8 -*-
"""用户画像记忆自检（Python 侧）：会话约束、显式偏好抽取/证据校验、画像渲染、Java 内部接口客户端。"""
import asyncio
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import test_after_sale_policy as th  # noqa: E402
from app.context import user_id_var  # noqa: E402
from app.graph1 import node as node_mod  # noqa: E402
from app.graph1.intent import Intent, IntentConstraints, ProfilePreference  # noqa: E402
from app.graph1.plan import Plan  # noqa: E402
from app.prompts.blocks import (  # noqa: E402
    render_constraints_block, render_focus_block, render_profile_block,
)
from app.save_focus import derive_focus  # noqa: E402
from app import tools  # noqa: E402


def check_focus_constraints_merge_and_render():
    focus = derive_focus(None, [], 10, {"price_max": 300, "category": "咖啡豆", "attributes": ["低酸"]})
    assert focus["constraints"] == {"price_max": 300, "category": "咖啡豆", "attributes": ["低酸"]}, focus
    # 下一轮只给新约束：旧约束保留，新值覆盖，属性合并去重
    focus = derive_focus(focus, [], 11, {"price_max": 500, "attributes": ["低酸", "无糖"]})
    assert focus["constraints"]["price_max"] == 500
    assert focus["constraints"]["category"] == "咖啡豆"
    assert focus["constraints"]["attributes"] == ["低酸", "无糖"], focus
    # 本轮未给约束：保留旧会话约束
    focus = derive_focus(focus, [], 12, {})
    assert focus["constraints"]["price_max"] == 500
    block = render_constraints_block(focus)
    assert "预算不高于 500 元" in block and "咖啡豆" in block and "低酸" in block, block
    focus_block = render_focus_block(focus)
    assert "会话约束" in focus_block and "预算不高于 500 元" in focus_block, focus_block
    assert render_focus_block(None) == "" and render_constraints_block(None) == ""
    # 幂等 turn_id 不重复应用
    old = derive_focus(None, [], 20, {"category": "咖啡豆"})
    assert derive_focus(old, [], 20, {"category": "手机"}) == old
    print("OK 会话约束：focus 合并/新值覆盖/属性去重/TTL 载体/渲染注入")


def check_explicit_preferences_validation():
    text = "我平时喜欢喝中度烘焙咖啡豆，以后预算按 300 内，不爱喝酸"
    intent = Intent(
        goal="chitchat", normalized_query="偏好",
        explicit_preferences=[
            ProfilePreference(attribute="flavor", value="中度烘焙", confidence=0.9, evidence="中度烘焙咖啡豆"),
            ProfilePreference(attribute="budget_max", value="300", confidence=0.9, evidence="以后预算按 300 内"),
            ProfilePreference(attribute="category", value="咖啡豆", confidence=0.9, evidence="我平时喜欢喝中度烘焙咖啡豆"),
            ProfilePreference(attribute="category", value="手机", confidence=0.9, evidence="我平时用手机"),  # 不在原话
            ProfilePreference(attribute="phone", value="13800000000", confidence=0.9, evidence="以后预算按 300 内"),  # 非白名单
            ProfilePreference(attribute="avoid", value="酸", confidence=0.2, evidence="不爱喝酸"),  # 置信度过低
        ],
    )
    normalized = node_mod._normalize_intent(intent, None, text)
    attrs = [(p.attribute, p.value) for p in normalized.explicit_preferences]
    assert attrs == [("flavor", "中度烘焙"), ("budget_max", "300"), ("category", "咖啡豆")], attrs
    # 非显式长期偏好/无证据不写
    intent2 = Intent(goal="chitchat", normalized_query="", explicit_preferences=[
        ProfilePreference(attribute="category", value="咖啡豆", confidence=0.9, evidence=""),
    ])
    normalized2 = node_mod._normalize_intent(intent2, None, text)
    assert normalized2.explicit_preferences == []
    # 用户实测样例：姓名 + 养宠物必须稳定进入显式偏好（LLM 漏抽时确定性兜底）
    intent_name = Intent(goal="chitchat", normalized_query="", explicit_preferences=[])
    normalized_name = node_mod._normalize_intent(intent_name, None, "记住，我叫张三")
    assert [(p.attribute, p.value) for p in normalized_name.explicit_preferences] == [("name", "张三")], \
        normalized_name.explicit_preferences
    assert normalized_name.explicit_preferences[0].evidence == "记住，我叫张三"
    intent_name2 = Intent(goal="chitchat", normalized_query="", explicit_preferences=[])
    normalized_name2 = node_mod._normalize_intent(intent_name2, None, "我叫张三")
    assert [(p.attribute, p.value) for p in normalized_name2.explicit_preferences] == [("name", "张三")]

    intent_pet = Intent(goal="chitchat", normalized_query="", explicit_preferences=[])
    normalized_pet = node_mod._normalize_intent(intent_pet, None, "我喜欢养宠物记住")
    assert [(p.attribute, p.value, p.attribute_label, p.cardinality)
            for p in normalized_pet.explicit_preferences] == [("pet", "养宠物", "宠物", "multi")], \
        normalized_pet.explicit_preferences
    assert normalized_pet.explicit_preferences[0].evidence == "我喜欢养宠物"
    # LLM 若返回内部类目 code（category=pet_supplies），同证据被兜底替换为 pet=养宠物
    intent_pet_code = Intent(goal="chitchat", normalized_query="", explicit_preferences=[
        ProfilePreference(attribute="category", value="pet_supplies", confidence=0.9, evidence="我喜欢养宠物"),
    ])
    normalized_pet2 = node_mod._normalize_intent(intent_pet_code, None, "我喜欢养宠物")
    assert [(p.attribute, p.value) for p in normalized_pet2.explicit_preferences] == [("pet", "养宠物")], \
        normalized_pet2.explicit_preferences
    # 带“记住”的明确爱好也走兜底
    intent_hobby = Intent(goal="chitchat", normalized_query="", explicit_preferences=[])
    normalized_hobby = node_mod._normalize_intent(intent_hobby, None, "记住，我喜欢爬山")
    assert [(p.attribute, p.value) for p in normalized_hobby.explicit_preferences] == [("hobby", "爬山")], \
        normalized_hobby.explicit_preferences
    # 开放属性：不依赖固定枚举；任意语义 key + 中文 label 自动保留，cardinality 透传
    intent_dynamic = Intent(goal="chitchat", normalized_query="", explicit_preferences=[
        ProfilePreference(attribute="favorite_color", attribute_label="喜欢的颜色", cardinality="single",
                          value="蓝色", confidence=0.9, evidence="我喜欢蓝色"),
    ])
    normalized_dynamic = node_mod._normalize_intent(intent_dynamic, None, "我喜欢蓝色")
    p = normalized_dynamic.explicit_preferences[0]
    assert (p.attribute, p.attribute_label, p.value, p.cardinality) == \
           ("favorite_color", "喜欢的颜色", "蓝色", "single"), p
    # 无 ASCII 的 key 自动生成稳定 attr_<hash>，中文 label 保留展示
    intent_cn_key = Intent(goal="chitchat", normalized_query="", explicit_preferences=[
        ProfilePreference(attribute="喜欢的颜色", attribute_label="喜欢的颜色", value="蓝色",
                          confidence=0.9, evidence="我喜欢蓝色", cardinality="single"),
    ])
    normalized_cn = node_mod._normalize_intent(intent_cn_key, None, "我喜欢蓝色")
    assert normalized_cn.explicit_preferences[0].attribute.startswith("attr_")
    assert normalized_cn.explicit_preferences[0].attribute_label == "喜欢的颜色"
    # 敏感 key/value 仍由服务端黑名单拒绝（不是属性白名单）
    intent_sensitive = Intent(goal="chitchat", normalized_query="", explicit_preferences=[
        ProfilePreference(attribute="bank_account", attribute_label="银行卡号", value="6222020200112233445",
                          confidence=0.9, evidence="我的银行卡是 6222020200112233445"),
    ])
    normalized_sensitive = node_mod._normalize_intent(intent_sensitive, None, "我的银行卡是 6222020200112233445")
    assert normalized_sensitive.explicit_preferences == [], normalized_sensitive.explicit_preferences
    print("OK 显式偏好：开放属性/证据逐字/敏感黑名单/置信度阈值/临时约束不混入/姓名与宠物兜底")


def check_finalize_persists_explicit_preferences():
    calls = []

    async def fake_save(source_id, prefs, timeout=2.0):
        calls.append((source_id, list(prefs)))
        return True

    old_save = node_mod.save_explicit_preferences
    token = user_id_var.set(900001)
    node_mod.save_explicit_preferences = fake_save
    try:
        intent = Intent(
            goal="chitchat", normalized_query="记一下我的偏好",
            constraints=IntentConstraints(price_max=300),
            explicit_preferences=[
                ProfilePreference(attribute="category", value="咖啡豆", confidence=0.9,
                                  evidence="我平时喜欢喝咖啡豆"),
            ],
        )
        out, _, _, store = th.run_graph(
            intent=intent,
            plan=Plan(steps=[]),
            answer="好的，我记住了您平时喜欢喝咖啡豆。",
            fakes={},
            user_message="我平时喜欢喝咖啡豆，预算300",
        )
        assert out["final_status"] == "SENT", out
        assert len(calls) == 1, calls
        source_id, prefs = calls[0]
        assert source_id == "conversation:7:turn:1", source_id
        assert prefs[0]["attribute"] == "category" and prefs[0]["value"] == "咖啡豆", prefs
        assert prefs[0]["evidence"] == "我平时喜欢喝咖啡豆", prefs

        # 用户实测样例：finalize 必须把姓名/养宠物候选真正提交 Java（证据来自用户原话）
        calls.clear()
        for msg, expected in (
            ("我喜欢养宠物记住", ("pet", "养宠物")),
            ("记住，我叫张三", ("name", "张三")),
        ):
            intent_case = Intent(goal="chitchat", normalized_query="", explicit_preferences=[])
            out_case, _, _, _ = th.run_graph(
                intent=intent_case, plan=Plan(steps=[]), answer="好的。",
                fakes={}, user_message=msg,
            )
            assert out_case["final_status"] == "SENT", out_case
            assert calls, msg
            prefs = calls[-1][1]
            assert (prefs[0]["attribute"], prefs[0]["value"]) == expected, (msg, prefs)
            assert prefs[0]["evidence"] in msg, (msg, prefs)

        # 关键点：session constraints 同时落 focus，显式偏好单独走 Java 接口
        assert store.calls, "focus_store 应被调用"
        new_focus = store.calls[-1][1]
        assert "constraints" in new_focus

        # 证据不匹配的候选在 parser 归一化阶段丢弃，不调用 Java
        calls.clear()
        intent_bad = Intent(
            goal="chitchat", normalized_query="",
            explicit_preferences=[
                ProfilePreference(attribute="category", value="手机", confidence=0.9, evidence="我平时喜欢用手机"),
            ],
        )
        out, _, _, _ = th.run_graph(
            intent=intent_bad, plan=Plan(steps=[]), answer="好的。",
            fakes={}, user_message="我平时喜欢喝咖啡豆",
        )
        assert out["final_status"] == "SENT"
        assert calls == [], calls

        # 回答失败也不能丢失已通过证据校验的显式偏好（公共 profile_extract 与回答成败解耦）
        calls.clear()
        intent_fail = Intent(
            goal="order", normalized_query="查订单",
            explicit_preferences=[
                ProfilePreference(attribute="flavor", value="中度烘焙", confidence=0.9,
                                  evidence="我平时喜欢中度烘焙咖啡豆"),
            ],
        )
        out_fail, _, _, _ = th.run_graph(
            intent=intent_fail, plan=Plan(steps=[]), answer="好的。",
            fakes={}, user_message="我平时喜欢中度烘焙咖啡豆",
        )
        assert out_fail["final_status"] == "FAILED", out_fail
        assert calls, "失败轮次也必须保存已校验的显式偏好"
        assert calls[-1][1][0]["value"] == "中度烘焙", calls
    finally:
        node_mod.save_explicit_preferences = old_save
        user_id_var.reset(token)
    print("OK 显式偏好落库：成功/澄清/失败轮次都保存已校验偏好；无证据不写；焦点仍保存")


def check_profile_rendering():
    profile = {
        "explicitPreferences": [
            {"attribute": "category", "attributeLabel": "偏好品类", "value": "咖啡豆"},
            {"attribute": "budget_max", "attributeLabel": "最高预算", "value": "300"},
            {"attribute": "favorite_color", "attributeLabel": "喜欢的颜色", "value": "蓝色"},
        ],
        "inferredTags": [
            {"attribute": "category_interest", "attributeLabel": "行为偏好品类",
             "value": "咖啡豆", "confidence": 0.72, "evidenceCount": 3},
        ],
    }
    block = render_profile_block(profile)
    assert "用户长期画像" in block and "用户明确偏好·偏好品类：咖啡豆" in block
    assert "用户明确偏好·喜欢的颜色：蓝色" in block, "开放属性 label 必须动态渲染，不依赖静态字典"
    assert "行为推断，仅作参考" in block and "当前用户消息与本段冲突时" in block, block
    assert "phone" not in block and "300" in block
    assert render_profile_block(None) == "" and render_profile_block({}) == ""
    print("OK 画像渲染：显式/推断标签分层、当前消息优先、推断标签标注仅参考、空画像不注入")


def check_profile_client_contract():
    calls = []
    original = tools._internal_json_request

    async def fake_internal(method, path, *, tool, params=None, json_body=None, timeout=8.0):
        calls.append((method, path, tool, params, json_body, timeout))
        if tool == "profile_read":
            return {"userId": 8, "version": 2, "explicitPreferences": [], "inferredTags": []}, None
        if tool == "profile_write":
            return {"userId": 8, "version": 3}, None
        return None, {"error_code": "upstream_error", "message": "boom", "detail": "boom"}

    tools._internal_json_request = fake_internal
    try:
        data = asyncio.run(tools.fetch_user_profile_snapshot())
        assert data and data["version"] == 2
        assert calls[-1][:3] == ("GET", "/internal/profile", "profile_read"), calls[-1]
        ok = asyncio.run(tools.save_explicit_preferences("conversation:7:turn:1", [
            {"attribute": "favorite_color", "attribute_label": "喜欢的颜色", "value": "蓝色",
             "confidence": 0.9, "evidence": "我喜欢蓝色", "cardinality": "single"},
            {"attribute": "", "value": "x", "evidence": "x"},
        ]))
        assert ok is True
        assert calls[-1][:3] == ("POST", "/internal/profile/preferences", "profile_write"), calls[-1]
        body = calls[-1][4]
        assert body["sourceId"] == "conversation:7:turn:1"
        assert body["preferences"] == [{
            "attribute": "favorite_color", "attributeLabel": "喜欢的颜色", "value": "蓝色",
            "confidence": 0.9, "evidence": "我喜欢蓝色", "cardinality": "single",
        }], body
        # Java 内部失败降级：不抛异常，返回 None/False
        async def fake_error(*args, **kwargs):
            return None, {"error_code": "upstream_error", "message": "down", "detail": "down"}
        tools._internal_json_request = fake_error
        assert asyncio.run(tools.fetch_user_profile_snapshot()) is None
        assert asyncio.run(tools.save_explicit_preferences("conversation:7:turn:2", [
            {"attribute": "category", "value": "咖啡豆", "confidence": 0.9, "evidence": "我喜欢咖啡豆"},
        ])) is False
    finally:
        tools._internal_json_request = original
    print("OK 画像客户端：Python 只经 Java /internal/profile 读写、参数/降级契约正确")


def main():
    check_focus_constraints_merge_and_render()
    check_explicit_preferences_validation()
    check_finalize_persists_explicit_preferences()
    check_profile_rendering()
    check_profile_client_contract()
    print("用户画像记忆自检全部通过")


if __name__ == "__main__":
    main()
