package com.chx.saleswithagent.Service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Java 售后规则元数据服务（规则单一事实源）。
 *
 * - 规则元数据：classpath:after-sale/after-sale-rules.json；
 * - 订单级资格判定（状态/售后类型/时效/秒杀/进行中售后）由元数据规则驱动，
 *   precheck 与 apply 共用同一套判定，避免“Python 一套、Java 一套”继续漂移；
 * - 商品行/数量/金额仍由 AfterSaleServiceImpl.evaluateItems 权威计算；
 * - policy_version 必须与 app.after-sale.policy-version、Python 政策 YAML 一致；
 *   启动时版本不一致直接失败，CI 由 Python policy_governance 做规则逐条对齐校验。
 */
@Service
@Slf4j
public class AfterSaleRuleMetadataService {

    private static final String METADATA_RESOURCE = "after-sale/after-sale-rules.json";
    private static final String DEFAULT_DECISION = "ineligible";
    private static final String DEFAULT_REASON = "RULE_NOT_MATCHED";
    private static final String DEFAULT_MESSAGE = "不好意思，不允许退货";
    private static final String DEFAULT_ERROR_CODE = "AFTER_SALE_NOT_ALLOWED";

    private final JsonNode metadata;
    private final JsonNode defaults;
    private final List<JsonNode> rules;
    private final String policyVersion;

    public AfterSaleRuleMetadataService(
            ObjectMapper objectMapper,
            @Value("${app.after-sale.policy-version:2026-12-21.2}") String configuredPolicyVersion) {
        try (InputStream in = new ClassPathResource(METADATA_RESOURCE).getInputStream()) {
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            this.metadata = objectMapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException("无法加载售后规则元数据 " + METADATA_RESOURCE + ": " + e.getMessage(), e);
        }
        this.policyVersion = metadata.path("policy_version").asText("");
        if (policyVersion.isBlank()) {
            throw new IllegalStateException("售后规则元数据缺少 policy_version");
        }
        if (configuredPolicyVersion != null && !policyVersion.equals(configuredPolicyVersion.trim())) {
            throw new IllegalStateException("售后规则元数据 policy_version=" + policyVersion
                    + " 与 app.after-sale.policy-version=" + configuredPolicyVersion + " 不一致");
        }
        this.defaults = metadata.path("defaults");
        List<JsonNode> loaded = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        JsonNode ruleNodes = metadata.path("rules");
        if (!ruleNodes.isArray() || ruleNodes.isEmpty()) {
            throw new IllegalStateException("售后规则元数据缺少 rules");
        }
        for (JsonNode rule : ruleNodes) {
            String id = rule.path("id").asText("");
            if (id.isBlank() || !ids.add(id)) {
                throw new IllegalStateException("售后规则元数据规则 id 为空或重复: " + id);
            }
            for (String field : List.of("when", "decision", "reason_code", "message")) {
                if (!rule.has(field)) {
                    throw new IllegalStateException("售后规则元数据规则 " + id + " 缺少字段 " + field);
                }
            }
            loaded.add(rule);
        }
        loaded.sort(Comparator
                .comparingInt((JsonNode r) -> r.path("priority").asInt(0))
                .reversed());
        this.rules = List.copyOf(loaded);
        log.info("售后规则元数据已加载 policyVersion={} rules={}", policyVersion, rules.size());
    }

    /** 返回元数据（供 /internal/aftersales/policy-metadata 与 Python/CI 对齐读取） */
    public JsonNode metadata() {
        return metadata;
    }

    public String policyVersion() {
        return policyVersion;
    }

    public int receiveWindowHours() {
        return metadata.path("receive_window_hours").asInt(168);
    }

    /**
     * 判定订单级售后资格；返回的 reasonCode/matchedRuleId 与 Python 政策规则 id 保持一一对应。
     * 事实缺失走三值逻辑，不能误判为 ineligible；当前订单事实完整时一般总能命中。
     */
    public Decision evaluate(Map<String, Object> facts) {
        Map<String, Object> safeFacts = facts == null ? Map.of() : facts;
        JsonNode firstUnknownRule = null;
        Set<String> unknownMissing = new LinkedHashSet<>();
        for (JsonNode rule : rules) {
            if (!rule.path("enabled").asBoolean(true)) {
                continue;
            }
            EvalState state = evaluateCondition(rule.get("when"), safeFacts);
            if (state.state == Tri.TRUE) {
                return decisionFromRule(rule);
            }
            if (state.state == Tri.UNKNOWN) {
                if (firstUnknownRule == null) {
                    firstUnknownRule = rule;
                    unknownMissing.addAll(state.missingFacts);
                }
            }
        }
        if (firstUnknownRule != null) {
            return new Decision(
                    "need_info",
                    "MISSING_FACTS",
                    null,
                    null,
                    "信息不足，暂时无法判断是否符合售后条件",
                    DEFAULT_ERROR_CODE,
                    firstUnknownRule.path("id").asText(null),
                    List.copyOf(unknownMissing));
        }
        return new Decision(
                defaults.path("decision").asText(DEFAULT_DECISION),
                defaults.path("reason_code").asText(DEFAULT_REASON),
                null,
                null,
                defaults.path("message").asText(DEFAULT_MESSAGE),
                DEFAULT_ERROR_CODE,
                null,
                List.of());
    }

    private Decision decisionFromRule(JsonNode rule) {
        String errorCode = rule.path("error_code").asText("");
        if (errorCode.isBlank()) {
            errorCode = DEFAULT_ERROR_CODE;
        }
        return new Decision(
                rule.path("decision").asText(DEFAULT_DECISION),
                rule.path("reason_code").asText(),
                rule.path("id").asText(),
                rule.path("title").asText(""),
                rule.path("message").asText(DEFAULT_MESSAGE),
                errorCode,
                null,
                List.of());
    }

    private EvalState evaluateCondition(JsonNode cond, Map<String, Object> facts) {
        if (cond == null || cond.isNull()) {
            return EvalState.FALSE;
        }
        if (cond.has("all")) {
            Set<String> missing = new LinkedHashSet<>();
            for (JsonNode child : cond.get("all")) {
                EvalState state = evaluateCondition(child, facts);
                if (state.state == Tri.FALSE) {
                    return EvalState.FALSE;
                }
                if (state.state == Tri.UNKNOWN) {
                    missing.addAll(state.missingFacts);
                }
            }
            return missing.isEmpty() ? EvalState.TRUE : new EvalState(Tri.UNKNOWN, missing);
        }
        if (cond.has("any")) {
            Set<String> missing = new LinkedHashSet<>();
            for (JsonNode child : cond.get("any")) {
                EvalState state = evaluateCondition(child, facts);
                if (state.state == Tri.TRUE) {
                    return EvalState.TRUE;
                }
                if (state.state == Tri.UNKNOWN) {
                    missing.addAll(state.missingFacts);
                }
            }
            return missing.isEmpty() ? EvalState.FALSE : new EvalState(Tri.UNKNOWN, missing);
        }
        if (cond.has("not")) {
            EvalState state = evaluateCondition(cond.get("not"), facts);
            return switch (state.state) {
                case TRUE -> EvalState.FALSE;
                case FALSE -> EvalState.TRUE;
                default -> state;
            };
        }
        return evaluateLeaf(cond, facts);
    }

    private EvalState evaluateLeaf(JsonNode cond, Map<String, Object> facts) {
        String fact = cond.path("fact").asText("");
        String op = cond.path("op").asText("");
        boolean present = facts.containsKey(fact);
        Object actual = present ? facts.get(fact) : null;
        if ("is_null".equals(op) || "is_not_null".equals(op)) {
            if (!present) {
                return unknown(fact);
            }
            boolean isNull = actual == null;
            boolean ok = "is_null".equals(op) ? isNull : !isNull;
            return ok ? EvalState.TRUE : EvalState.FALSE;
        }
        if (!present || actual == null) {
            return unknown(fact);
        }
        if ("eq".equals(op)) {
            return valuesEqual(actual, jsonValue(cond.get("value"))) ? EvalState.TRUE : EvalState.FALSE;
        }
        if ("ne".equals(op)) {
            return valuesEqual(actual, jsonValue(cond.get("value"))) ? EvalState.FALSE : EvalState.TRUE;
        }
        if ("in".equals(op) || "not_in".equals(op)) {
            JsonNode value = cond.get("value");
            if (value == null || !value.isArray()) {
                return EvalState.FALSE;
            }
            boolean found = false;
            for (JsonNode item : value) {
                if (valuesEqual(actual, jsonValue(item))) {
                    found = true;
                    break;
                }
            }
            boolean ok = "in".equals(op) ? found : !found;
            return ok ? EvalState.TRUE : EvalState.FALSE;
        }
        if (List.of("lte", "lt", "gte", "gt").contains(op)) {
            if (!(actual instanceof Number actualNumber)) {
                return EvalState.FALSE;
            }
            Object target = jsonValue(cond.get("value"));
            if (!(target instanceof Number targetNumber)) {
                return EvalState.FALSE;
            }
            int compare = new BigDecimal(actualNumber.toString())
                    .compareTo(new BigDecimal(targetNumber.toString()));
            boolean ok = switch (op) {
                case "lte" -> compare <= 0;
                case "lt" -> compare < 0;
                case "gte" -> compare >= 0;
                case "gt" -> compare > 0;
                default -> false;
            };
            return ok ? EvalState.TRUE : EvalState.FALSE;
        }
        throw new IllegalStateException("售后规则元数据存在不支持的运算符: " + op);
    }

    private boolean valuesEqual(Object actual, Object expected) {
        if (actual instanceof Number a && expected instanceof Number b) {
            return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
        }
        if (actual instanceof Boolean || expected instanceof Boolean) {
            return Objects.equals(actual, expected);
        }
        return Objects.equals(actual, expected);
    }

    /** JSON 值转 Java 基础类型：整数统一 Long、浮点 Double、数组 List、对象 Map */
    private Object jsonValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode child : node) {
                list.add(jsonValue(child));
            }
            return list;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (String name : node.propertyNames()) {
                map.put(name, jsonValue(node.get(name)));
            }
            return map;
        }
        return node.asText();
    }

    private EvalState unknown(String fact) {
        return new EvalState(Tri.UNKNOWN, Set.of(fact));
    }

    private enum Tri {TRUE, FALSE, UNKNOWN}

    private record EvalState(Tri state, Set<String> missingFacts) {
        private static final EvalState TRUE = new EvalState(Tri.TRUE, Set.of());
        private static final EvalState FALSE = new EvalState(Tri.FALSE, Set.of());
    }

    /** 订单级规则判定结果 */
    public record Decision(String decision,
                           String reasonCode,
                           String matchedRuleId,
                           String matchedRuleTitle,
                           String message,
                           String errorCode,
                           String pendingRuleId,
                           List<String> missingFacts) {
    }
}
