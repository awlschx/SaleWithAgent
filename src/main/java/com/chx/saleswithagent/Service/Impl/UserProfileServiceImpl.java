package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.UserProfilePreferenceRequest;
import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.Outbox.OutboxEventTypes;
import com.chx.saleswithagent.Repository.UserProfileRepository;
import com.chx.saleswithagent.Service.UserProfileService;
import com.chx.saleswithagent.VO.UserProfileEntryVO;
import com.chx.saleswithagent.VO.UserProfileVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 用户画像服务：Java/MySQL 是画像主数据权威，Python 只通过内部接口提交显式偏好候选。
 *
 * 治理口径（用户确认方案 B）：按现有服务协议默认可生成长期画像，暂不强制单独同意；
 * 用户可通过 /api/profile 查看并清除画像。
 */
@Service
@Slf4j
public class UserProfileServiceImpl implements UserProfileService {

    /**
     * 开放属性：不再维护属性 allowlist。
     * Agent 根据用户输入判断是否记、记成什么属性；服务端用敏感信息黑名单、证据与结构校验兜底，
     * 普通属性直接生效（无 pending/人工审核），由属性注册表自动规范化。
     */
    private static final Pattern ATTRIBUTE_KEY = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
    private static final Pattern FORBIDDEN_ATTRIBUTE_KEY = Pattern.compile(
            "(password|passwd|pwd|token|secret|otp|verification|captcha|phone|mobile|telephone|email|mail|"
                    + "id_?card|identity|passport|bank|card_?no|credit|debit|ssn)");
    private static final Pattern FORBIDDEN_ATTRIBUTE_LABEL = Pattern.compile(
            "(密码|口令|验证码|银行卡|信用卡|借记卡|身份证|护照|手机号|电话号码|联系电话|邮箱|电子邮件|微信号|详细住址|家庭住址|门牌号)");
    private static final Pattern SENSITIVE_VALUE = Pattern.compile(
            "(?:1[3-9]\\d{9}|[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}|(?<!\\d)\\d{17}[\\dXx](?!\\d))");

    private static final int MAX_PREFERENCES_PER_REQUEST = 20;
    private static final int MAX_VALUE_LENGTH = 200;
    private static final int MAX_EVIDENCE_LENGTH = 500;
    private static final int MAX_ATTRIBUTE_LABEL_LENGTH = 100;
    private static final int BEHAVIOR_WINDOW_DAYS = 90;
    private static final int INFERRED_TAG_LIMIT = 5;

    /** 每用户画像条目上限（显式+推断合计）；用户确认 60 条，可通过配置覆盖。 */
    @Value("${app.profile.max-entries:60}")
    private int maxEntries = 60;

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

        // 先整体校验，避免部分写入；属性开放，但敏感信息/结构/证据 fail closed
        List<NormalizedPreference> normalized = new ArrayList<>();
        for (UserProfilePreferenceRequest.PreferenceItem item : items) {
            if (item == null) {
                continue;
            }
            String attribute = trim(item.getAttribute()).toLowerCase(Locale.ROOT);
            String attributeLabel = cleanLabel(item.getAttributeLabel());
            if (attributeLabel.isEmpty()) {
                attributeLabel = attribute;
            }
            String value = trim(item.getValue());
            String evidence = trim(item.getEvidence());
            if (!ATTRIBUTE_KEY.matcher(attribute).matches()) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像属性 key 不合法: " + attribute);
            }
            if (attributeLabel.length() > MAX_ATTRIBUTE_LABEL_LENGTH) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像属性标签过长: " + attribute);
            }
            if (FORBIDDEN_ATTRIBUTE_KEY.matcher(attribute).find()
                    || FORBIDDEN_ATTRIBUTE_LABEL.matcher(attributeLabel).find()) {
                throw new BizException(ErrorCode.COMMON_ERROR, "禁止将敏感属性写入画像: " + attribute);
            }
            if (value.isEmpty() || value.length() > MAX_VALUE_LENGTH) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像值不能为空或过长: " + attribute);
            }
            if (SENSITIVE_VALUE.matcher(value).find()) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像值包含敏感个人信息，拒绝写入: " + attribute);
            }
            if (evidence.isEmpty() || evidence.length() > MAX_EVIDENCE_LENGTH) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像证据不能为空或过长: " + attribute);
            }
            double confidence = item.getConfidence() == null ? 0.8 : item.getConfidence();
            if (Double.isNaN(confidence) || confidence < 0 || confidence > 1) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像置信度必须在 0~1 之间");
            }
            String cardinality = trim(item.getCardinality()).toLowerCase(Locale.ROOT);
            if (cardinality.isEmpty()) {
                cardinality = "multi";
            }
            if (!"single".equals(cardinality) && !"multi".equals(cardinality)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "画像属性基数 must be single/multi: " + attribute);
            }
            normalized.add(new NormalizedPreference(attribute, attributeLabel, cardinality,
                    value, evidence, confidence));
        }
        if (normalized.isEmpty()) {
            return profileRepository.loadProfile(userId);
        }

        boolean changed = false;
        for (NormalizedPreference p : normalized) {
            // 自动登记开放属性；精确 key 命中优先，否则按中文 label 自动归并同义属性
            UserProfileRepository.AttributeMeta meta = profileRepository.ensureAttribute(
                    p.attribute(), p.attributeLabel(), p.cardinality(), "llm");
            String canonicalAttribute = meta.key();
            String canonicalLabel = meta.label();
            boolean inserted = profileRepository.insertEvidenceIfAbsent(
                    userId, canonicalAttribute, p.value(), sourceId, p.evidence(), p.confidence());
            if (!inserted) {
                // 同来源重试幂等：证据已存在，不再累加条目
                continue;
            }
            if ("single".equalsIgnoreCase(meta.cardinality())) {
                profileRepository.deleteOtherExplicitValues(userId, canonicalAttribute, p.value());
            }
            profileRepository.upsertExplicitEntry(
                    userId, canonicalAttribute, canonicalLabel, p.value(), p.confidence());
            changed = true;
        }
        int evicted = enforceEntryLimit(userId);
        if (changed) {
            meterRegistry.counter("profile.preferences.updated", "source", "agent").increment();
        }
        if (changed || evicted > 0) {
            profileRepository.touchProfile(userId);
        }
        return profileRepository.loadProfile(userId);
    }

    /**
     * 每用户画像容量治理：显式+推断合计超过 maxEntries（默认 60）时，
     * 按贡献度从低到高淘汰上限的 1/3（60→20 条），保留约 2/3 容量，避免每写一条就抖动。
     * 贡献度（从低到高淘汰）：
     *   显式偏好 +100，推断标签 +0；
     *   + confidence*30；
     *   + min(evidence_count,20)*3；
     *   最近证据 ≤30 天 +20，≤90 天 +10；
     *   同分淘汰最旧条目。
     */
    private int enforceEntryLimit(long userId) {
        int limit = Math.max(3, maxEntries);
        profileRepository.deleteExpiredEntries(userId);
        int count = profileRepository.countEntries(userId);
        if (count <= limit) {
            return 0;
        }
        int batch = Math.max(1, limit / 3);
        int totalEvicted = 0;
        while (count > limit) {
            List<UserProfileEntryVO> entries = profileRepository.listEntriesForEviction(userId);
            if (entries.size() <= limit) {
                break;
            }
            entries.sort(Comparator
                    .comparingDouble(this::contributionScore)
                    .thenComparing(e -> e.getUpdatedAt() == null ? LocalDateTime.MIN : e.getUpdatedAt())
                    .thenComparing(e -> e.getId() == null ? Long.MIN_VALUE : e.getId()));
            List<Long> victimIds = entries.stream()
                    .limit(batch)
                    .map(UserProfileEntryVO::getId)
                    .toList();
            int deleted = profileRepository.deleteEntriesByIds(userId, victimIds);
            if (deleted <= 0) {
                break;
            }
            totalEvicted += deleted;
            count = profileRepository.countEntries(userId);
        }
        if (totalEvicted > 0) {
            meterRegistry.counter("profile.entries.evicted").increment(totalEvicted);
            log.info("profile entry cap enforced userId={} limit={} evicted={} remaining={}",
                    userId, limit, totalEvicted, count);
        }
        return totalEvicted;
    }

    private double contributionScore(UserProfileEntryVO e) {
        double score = "explicit".equalsIgnoreCase(e.getEntryType()) ? 100.0 : 0.0;
        double confidence = e.getConfidence() == null ? 0.0 : e.getConfidence();
        score += Math.max(0.0, Math.min(1.0, confidence)) * 30.0;
        int evidenceCount = e.getEvidenceCount() == null ? 0 : Math.max(0, e.getEvidenceCount());
        score += Math.min(20, evidenceCount) * 3.0;
        LocalDateTime reference = e.getLastEvidenceAt() != null ? e.getLastEvidenceAt() : e.getUpdatedAt();
        if (reference != null) {
            long days = Duration.between(reference, LocalDateTime.now()).toDays();
            if (days <= 30) {
                score += 20.0;
            } else if (days <= 90) {
                score += 10.0;
            }
        }
        return score;
    }

    private String cleanLabel(String value) {
        if (value == null) return "";
        return value.replaceAll("\\s+", " ").trim();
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
        int evicted = enforceEntryLimit(signal.userId());
        profileRepository.touchProfile(signal.userId());
        meterRegistry.counter("profile.behavior.events", "event", eventType).increment();
        meterRegistry.counter("profile.tags.recomputed").increment();
        if (evicted > 0) {
            log.info("profile behavior tag update triggered cap eviction userId={} evicted={}",
                    signal.userId(), evicted);
        }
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

    private record NormalizedPreference(String attribute, String attributeLabel, String cardinality,
                                        String value, String evidence, double confidence) {
    }

    private record BehaviorSignal(long userId, LocalDate statDate, String metric, List<BehaviorItem> items) {
    }

    private record BehaviorItem(String category, long delta) {
    }
}
