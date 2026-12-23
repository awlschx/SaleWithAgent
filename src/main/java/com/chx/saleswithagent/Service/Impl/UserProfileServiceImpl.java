package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.UserProfilePreferenceRequest;
import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.Outbox.OutboxEventTypes;
import com.chx.saleswithagent.Repository.UserProfileRepository;
import com.chx.saleswithagent.Service.UserProfileService;
import com.chx.saleswithagent.VO.UserProfileVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 用户画像服务：Java/MySQL 是画像主数据权威，Python 只通过内部接口提交显式偏好候选。
 *
 * 治理口径（用户确认方案 B）：按现有服务协议默认可生成长期画像，暂不强制单独同意；
 * 用户可通过 /api/profile 查看并清除画像。
 */
@Service
@Slf4j
public class UserProfileServiceImpl implements UserProfileService {

    /** 显式偏好属性白名单；禁止自由写敏感字段。 */
    static final Set<String> ALLOWED_ATTRIBUTES = Set.of(
            "category", "brand", "flavor", "size", "scene", "recipient",
            "budget_max", "budget_min", "avoid", "style", "other");

    /** 单值属性：新值覆盖旧值；其余属性可多值累积。 */
    static final Set<String> SINGLE_VALUED_ATTRIBUTES = Set.of(
            "budget_max", "budget_min", "size", "scene", "recipient");

    private static final int MAX_PREFERENCES_PER_REQUEST = 20;
    private static final int MAX_VALUE_LENGTH = 100;
    private static final int MAX_EVIDENCE_LENGTH = 500;
    private static final int BEHAVIOR_WINDOW_DAYS = 90;
    private static final int INFERRED_TAG_LIMIT = 5;

    @Resource
    private UserProfileRepository profileRepository;
    @Resource
    private ObjectMapper objectMapper;
    @Resource
    private MeterRegistry meterRegistry;

    @Override
    @Transactional(readOnly = true)
    public UserProfileVO getProfile(long userId) {
        return profileRepository.loadProfile(userId);
    }

    @Override
    @Transactional
    public UserProfileVO recordExplicitPreferences(long userId, UserProfilePreferenceRequest request) {
        if (request == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少画像请求");
        }
        String sourceId = trim(request.getSourceId());
        if (sourceId.isEmpty() || sourceId.length() > 128) {
            throw new BizException(ErrorCode.COMMON_ERROR, "画像来源标识缺失或过长");
        }
        List<UserProfilePreferenceRequest.PreferenceItem> items =
                request.getPreferences() == null ? List.of() : request.getPreferences();
        if (items.size() > MAX_PREFERENCES_PER_REQUEST) {
            throw new BizException(ErrorCode.COMMON_ERROR, "单次画像偏好数量过多");
        }

        // 先整体校验，避免部分写入；非法候选 fail closed 由 Python 记录
        List<NormalizedPreference> normalized = new ArrayList<>();
        for (UserProfilePreferenceRequest.PreferenceItem item : items) {
            if (item == null) {
                continue;
            }
            String attribute = trim(item.getAttribute()).toLowerCase();
            String value = trim(item.getValue());
            String evidence = trim(item.getEvidence());
            if (!ALLOWED_ATTRIBUTES.contains(attribute)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "不支持的画像属性: " + attribute);
            }
            if (value.isEmpty() || value.length() > MAX_VALUE_LENGTH) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像值不能为空或过长: " + attribute);
            }
            if (evidence.isEmpty() || evidence.length() > MAX_EVIDENCE_LENGTH) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像证据不能为空或过长: " + attribute);
            }
            double confidence = item.getConfidence() == null ? 0.8 : item.getConfidence();
            if (Double.isNaN(confidence) || confidence < 0 || confidence > 1) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像置信度必须在 0~1 之间");
            }
            normalized.add(new NormalizedPreference(attribute, value, evidence, confidence));
        }
        if (normalized.isEmpty()) {
            return profileRepository.loadProfile(userId);
        }

        boolean changed = false;
        for (NormalizedPreference p : normalized) {
            boolean inserted = profileRepository.insertEvidenceIfAbsent(
                    userId, p.attribute(), p.value(), sourceId, p.evidence(), p.confidence());
            if (!inserted) {
                // 同来源重试幂等：证据已存在，不再累加条目
                continue;
            }
            if (SINGLE_VALUED_ATTRIBUTES.contains(p.attribute())) {
                profileRepository.deleteOtherExplicitValues(userId, p.attribute(), p.value());
            }
            profileRepository.upsertExplicitEntry(userId, p.attribute(), p.value(), p.confidence());
            changed = true;
        }
        if (changed) {
            profileRepository.touchProfile(userId);
            meterRegistry.counter("profile.preferences.updated", "source", "agent").increment();
        }
        return profileRepository.loadProfile(userId);
    }

    @Override
    @Transactional
    public boolean clearProfile(long userId) {
        profileRepository.clearProfile(userId);
        meterRegistry.counter("profile.cleared").increment();
        log.info("user profile cleared userId={}", userId);
        return true;
    }

    @Override
    @Transactional
    public void applyBehaviorEvent(OutboxEvent event) {
        if (event == null || event.getEventType() == null) {
            return;
        }
        String eventType = event.getEventType();
        BehaviorSignal signal = parseBehaviorSignal(eventType, event.getPayload());
        if (signal == null) {
            return;
        }
        for (BehaviorItem item : signal.items()) {
            if (item.category() == null || item.category().isBlank() || item.delta() == 0) {
                continue;
            }
            profileRepository.upsertBehaviorDaily(
                    signal.userId(), signal.statDate(), signal.metric(), item.category(), item.delta());
        }
        List<UserProfileRepository.CategoryScore> scores = profileRepository.selectCategoryScores(
                signal.userId(), BEHAVIOR_WINDOW_DAYS, INFERRED_TAG_LIMIT);
        profileRepository.replaceInferredCategoryTags(signal.userId(), scores);
        profileRepository.touchProfile(signal.userId());
        meterRegistry.counter("profile.behavior.events", "event", eventType).increment();
        meterRegistry.counter("profile.tags.recomputed").increment();
    }

    private BehaviorSignal parseBehaviorSignal(String eventType, String payloadJson) {
        if (!(eventType.startsWith("order.") || eventType.startsWith("user."))) {
            return null;
        }
        String metric;
        if (OutboxEventTypes.ORDER_CREATED.equals(eventType) || OutboxEventTypes.ORDER_PAID.equals(eventType)) {
            metric = "order";
        } else if (OutboxEventTypes.USER_FAVORITE_ADDED.equals(eventType)
                || OutboxEventTypes.USER_FAVORITE_REMOVED.equals(eventType)) {
            metric = "favorite";
        } else if (OutboxEventTypes.USER_CART_ITEM_ADDED.equals(eventType)
                || OutboxEventTypes.USER_CART_ITEM_REMOVED.equals(eventType)
                || OutboxEventTypes.USER_CART_ITEM_UPDATED.equals(eventType)) {
            metric = "cart_add";
        } else if (OutboxEventTypes.USER_REVIEW_CREATED.equals(eventType)) {
            metric = "review";
        } else if (OutboxEventTypes.USER_AFTER_SALE_APPLIED.equals(eventType)
                || OutboxEventTypes.USER_AFTER_SALE_CANCELED.equals(eventType)
                || OutboxEventTypes.USER_AFTER_SALE_RETURN_SUBMITTED.equals(eventType)) {
            metric = "after_sale";
        } else if (OutboxEventTypes.USER_COUPON_CLAIMED.equals(eventType)) {
            metric = "coupon_claim";
        } else if (OutboxEventTypes.USER_ADDRESS_CREATED.equals(eventType)
                || OutboxEventTypes.USER_ADDRESS_UPDATED.equals(eventType)
                || OutboxEventTypes.USER_ADDRESS_DELETED.equals(eventType)
                || OutboxEventTypes.USER_ADDRESS_SET_DEFAULT.equals(eventType)) {
            metric = "address_change";
        } else {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(payloadJson);
            JsonNode userIdNode = root.get("userId");
            if (userIdNode == null || userIdNode.isNull()) {
                return null;
            }
            long userId = userIdNode.asLong();
            if (userId <= 0) {
                return null;
            }
            LocalDate statDate = parseDate(root.path("occurredAt").asText(""));
            List<BehaviorItem> items = new ArrayList<>();
            if (metric.equals("order")) {
                JsonNode orderItems = root.get("items");
                if (orderItems != null && orderItems.isArray()) {
                    for (JsonNode node : orderItems) {
                        JsonNode pidNode = node.get("productId");
                        if (pidNode == null || pidNode.isNull()) {
                            continue;
                        }
                        long productId = pidNode.asLong();
                        String category = productCategory(productId);
                        long qty = node.path("quantity").asLong(1);
                        items.add(new BehaviorItem(category, Math.max(1, qty)));
                    }
                }
            } else if (metric.equals("after_sale")) {
                items.add(new BehaviorItem(root.path("afterSaleType").asText("UNKNOWN"), 1));
            } else if (metric.equals("coupon_claim")) {
                items.add(new BehaviorItem("coupon", 1));
            } else if (metric.equals("address_change")) {
                items.add(new BehaviorItem(root.path("action").asText("change"), 1));
            } else {
                JsonNode pidNode = root.get("productId");
                if (pidNode != null && !pidNode.isNull()) {
                    long productId = pidNode.asLong();
                    String category = productCategory(productId);
                    long delta;
                    if (OutboxEventTypes.USER_FAVORITE_REMOVED.equals(eventType)) {
                        delta = -1;
                    } else if (OutboxEventTypes.USER_CART_ITEM_REMOVED.equals(eventType)) {
                        delta = -Math.max(1, root.path("quantity").asLong(1));
                    } else if (OutboxEventTypes.USER_CART_ITEM_UPDATED.equals(eventType)) {
                        delta = root.path("deltaQuantity").asLong(0);
                    } else if (OutboxEventTypes.USER_CART_ITEM_ADDED.equals(eventType)
                            || OutboxEventTypes.USER_REVIEW_CREATED.equals(eventType)) {
                        delta = Math.max(1, root.path("quantity").asLong(1));
                    } else {
                        delta = 1;
                    }
                    if (delta != 0) {
                        items.add(new BehaviorItem(category, delta));
                    }
                }
            }
            if (items.isEmpty()) {
                return null;
            }
            return new BehaviorSignal(userId, statDate, metric, items);
        } catch (Exception e) {
            // 单条脏事件不阻塞 Kafka 消费组；记录后丢弃，由业务事件重建
            log.warn("忽略无法解析的画像行为事件 type={} err={}", eventType, e.toString());
            return null;
        }
    }

    private String productCategory(long productId) {
        try {
            return profileRepository.findProductCategory(productId);
        } catch (Exception e) {
            log.debug("查询商品类目失败 productId={} err={}", productId, e.toString());
            return null;
        }
    }

    private LocalDate parseDate(String value) {
        if (value != null && !value.isBlank()) {
            try {
                return LocalDateTime.parse(value).toLocalDate();
            } catch (Exception ignore) {
                try {
                    return LocalDate.parse(value);
                } catch (Exception ignore2) {
                    // fall through
                }
            }
        }
        return LocalDate.now();
    }

    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private record NormalizedPreference(String attribute, String value, String evidence, double confidence) {
    }

    private record BehaviorSignal(long userId, LocalDate statDate, String metric, List<BehaviorItem> items) {
    }

    private record BehaviorItem(String category, long delta) {
    }
}
