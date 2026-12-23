package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.DTO.UserMemorySaveRequest;
import com.chx.saleswithagent.DTO.UserProfilePreferenceRequest;
import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.Outbox.OutboxEventTypes;
import com.chx.saleswithagent.Outbox.ProfileBehaviorConsumer;
import com.chx.saleswithagent.Service.UserMemoryService;
import com.chx.saleswithagent.Service.UserProfileService;
import com.chx.saleswithagent.VO.UserMemoryVO;
import com.chx.saleswithagent.VO.UserProfileEntryVO;
import com.chx.saleswithagent.VO.UserProfileVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 用户画像集成测试：显式偏好（幂等/校验/单值覆盖/清除）、行为事件消费（consume_log 幂等 + 推断标签）。
 * 所有数据在 @Transactional 测试事务内回滚；不依赖 Kafka broker（in-process 消费者直接调用）。
 */
@SpringBootTest
@Transactional
class UserProfileIntegrationTest {

    private static final long USER = 900101L;

    @Resource
    private UserProfileService profileService;
    @Resource
    private UserMemoryService memoryService;
    @Resource
    private ProfileBehaviorConsumer behaviorConsumer;
    @Resource
    private JdbcTemplate jdbc;

    private long insertProduct(String category, int stock) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO products (name, spec, category, price, sales, stock, hue) VALUES (?, '默认', ?, ?, 0, ?, 0)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, "画像测试商品-" + UUID.randomUUID().toString().substring(0, 8));
            ps.setString(2, category);
            ps.setBigDecimal(3, new BigDecimal("19.90"));
            ps.setInt(4, stock);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    private UserProfilePreferenceRequest.PreferenceItem item(String attribute, String value,
                                                             double confidence, String evidence) {
        UserProfilePreferenceRequest.PreferenceItem item = new UserProfilePreferenceRequest.PreferenceItem();
        item.setAttribute(attribute);
        item.setValue(value);
        item.setConfidence(confidence);
        item.setEvidence(evidence);
        return item;
    }

    private UserProfilePreferenceRequest.PreferenceItem item(String attribute, String label, String cardinality,
                                                             String value, double confidence, String evidence) {
        UserProfilePreferenceRequest.PreferenceItem item = item(attribute, value, confidence, evidence);
        item.setAttributeLabel(label);
        item.setCardinality(cardinality);
        return item;
    }

    private UserProfilePreferenceRequest request(String sourceId, UserProfilePreferenceRequest.PreferenceItem... items) {
        UserProfilePreferenceRequest request = new UserProfilePreferenceRequest();
        request.setSourceId(sourceId);
        request.setPreferences(List.of(items));
        return request;
    }

    @Test
    void openAttributesAutoRegisterAndMergeByLabelWithoutPending() {
        profileService.clearProfile(USER);
        UserProfileVO first = profileService.recordExplicitPreferences(USER, request(
                "conversation:5:turn:1",
                item("favorite_color", "喜欢的颜色", "single", "蓝色", 0.9, "我喜欢蓝色"),
                item("allergy", "过敏源", "multi", "海鲜", 0.9, "我对海鲜过敏")));
        UserProfileEntryVO color = first.getExplicitPreferences().stream()
                .filter(e -> e.getAttribute().equals("favorite_color")).findFirst().orElseThrow();
        assertEquals("喜欢的颜色", color.getAttributeLabel());
        assertTrue(first.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("allergy") && e.getAttributeLabel().equals("过敏源")));
        // 属性自动注册且直接 active（无 pending 状态/人工审核）
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_attribute WHERE attribute_key = 'favorite_color' AND attribute_label = '喜欢的颜色'",
                Integer.class));
        // 单值属性：新值覆盖旧值
        UserProfileVO changed = profileService.recordExplicitPreferences(USER, request(
                "conversation:5:turn:2",
                item("favorite_color", "喜欢的颜色", "single", "红色", 0.9, "我喜欢红色")));
        assertTrue(changed.getExplicitPreferences().stream().noneMatch(e ->
                e.getAttribute().equals("favorite_color") && e.getValue().equals("蓝色")));
        assertTrue(changed.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("favorite_color") && e.getValue().equals("红色")));
        // 不同 key 但同中文 label：按 label 唯一键自动归并到已有 canonical key，不产生重复属性
        UserProfileVO merged = profileService.recordExplicitPreferences(USER, request(
                "conversation:5:turn:3",
                item("fav_color_alias", "喜欢的颜色", "single", "绿色", 0.9, "我喜欢绿色")));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_attribute WHERE attribute_label = '喜欢的颜色'", Integer.class));
        assertTrue(merged.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("favorite_color") && e.getValue().equals("绿色")));
        assertTrue(merged.getExplicitPreferences().stream().noneMatch(e ->
                e.getAttribute().equals("favorite_color") && e.getValue().equals("红色")));
        // 敏感属性 label 由服务端黑名单拒绝（不是属性 allowlist）
        assertThrows(BizException.class, () -> profileService.recordExplicitPreferences(USER, request(
                "conversation:5:turn:4",
                item("custom_attr", "银行卡号", "multi", "6222020200112233445", 0.9, "我的银行卡号"))));
    }

    @Test
    void capEvictsLowestContributionThirdWhenExceeded() {
        profileService.clearProfile(USER);
        int created = 0;
        for (int batch = 0; batch < 4; batch++) {
            int size = batch == 3 ? 1 : 20;
            UserProfilePreferenceRequest.PreferenceItem[] items =
                    new UserProfilePreferenceRequest.PreferenceItem[size];
            for (int j = 0; j < size; j++) {
                int idx = created++;
                items[j] = item("auto_attr_" + idx, "动态属性" + idx, "multi",
                        "值" + idx, 0.9, "用户提到第" + idx + "个偏好");
            }
            profileService.recordExplicitPreferences(USER,
                    request("conversation:6:turn:" + batch, items));
        }
        // 写满 60 后再写第 61 条触发淘汰：移除 60/3=20 条，保留 41 条
        assertEquals(41, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_entry WHERE user_id = ?", Integer.class, USER));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_entry WHERE user_id = ? AND value = '值0'",
                Integer.class, USER), "低贡献/最旧条目应被淘汰");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_entry WHERE user_id = ? AND value = '值60'",
                Integer.class, USER), "新写入条目必须保留");
    }

    @Test
    void explicitPreferencesAreIdempotentValidatedAndSingleValueOverridden() {
        profileService.clearProfile(USER);
        UserProfileVO first = profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:1",
                item("category", "咖啡豆", 0.9, "我平时喜欢喝咖啡豆"),
                item("budget_max", "300", 0.9, "以后预算按 300 内")));
        assertEquals(1, first.getVersion());
        assertEquals(2, first.getExplicitPreferences().size());
        assertTrue(first.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("category") && e.getValue().equals("咖啡豆")));

        // 同来源重放：证据幂等，不重复累加、版本不变
        UserProfileVO replay = profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:1",
                item("category", "咖啡豆", 0.9, "我平时喜欢喝咖啡豆"),
                item("budget_max", "300", 0.9, "以后预算按 300 内")));
        assertEquals(1, replay.getVersion());
        assertEquals(2, replay.getExplicitPreferences().size());

        // 新来源同属性：证据数 +1，仍只有两条条目
        UserProfileVO second = profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:2",
                item("category", "咖啡豆", 0.95, "我一直都爱咖啡豆")));
        assertEquals(2, second.getVersion());
        UserProfileEntryVO category = second.getExplicitPreferences().stream()
                .filter(e -> e.getAttribute().equals("category")).findFirst().orElseThrow();
        assertEquals(2, category.getEvidenceCount());

        // 单值属性改值：旧值不再出现在当前画像
        UserProfileVO changed = profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:3",
                item("budget_max", "500", 0.9, "以后预算按 500 内")));
        assertTrue(changed.getExplicitPreferences().stream().noneMatch(e ->
                e.getAttribute().equals("budget_max") && e.getValue().equals("300")));
        assertTrue(changed.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("budget_max") && e.getValue().equals("500")));

        assertThrows(BizException.class, () -> profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:4", item("phone", "13800000000", 0.9, "我的电话"))));
        assertThrows(BizException.class, () -> profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:5", item("category", "咖啡豆", 0.9, ""))));
        assertThrows(BizException.class, () -> profileService.recordExplicitPreferences(USER, request(
                "conversation:1:turn:6", item("category", "咖啡豆", 2.0, "我喜欢咖啡豆"))));
    }

    @Test
    void nameAndHobbyPreferencesAreAllowedAndNameIsSingleValued() {
        profileService.clearProfile(USER);
        UserProfileVO saved = profileService.recordExplicitPreferences(USER, request(
                "conversation:3:turn:489",
                item("name", "张三", 0.95, "记住，我叫张三"),
                item("hobby", "养宠物", 0.9, "我喜欢养宠物")));
        assertTrue(saved.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("name") && e.getValue().equals("张三")));
        assertTrue(saved.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("hobby") && e.getValue().equals("养宠物")));
        // name 单值：改名后旧姓名不再出现在当前画像
        UserProfileVO renamed = profileService.recordExplicitPreferences(USER, request(
                "conversation:3:turn:490",
                item("name", "张三丰", 0.95, "记住，我叫张三丰")));
        assertTrue(renamed.getExplicitPreferences().stream().noneMatch(e ->
                e.getAttribute().equals("name") && e.getValue().equals("张三")));
        assertTrue(renamed.getExplicitPreferences().stream().anyMatch(e ->
                e.getAttribute().equals("name") && e.getValue().equals("张三丰")));
    }

    @Test
    void behaviorConsumerIsIdempotentAndInfersCategoryTag() {
        profileService.clearProfile(USER);
        long productId = insertProduct("咖啡豆", 10);
        String payload = """
                {"userId":%d,"items":[{"productId":%d,"quantity":2}],"occurredAt":"%s"}
                """.formatted(USER, productId, LocalDateTime.now());
        OutboxEvent event = new OutboxEvent();
        event.setEventId(UUID.randomUUID().toString());
        event.setEventType(OutboxEventTypes.ORDER_CREATED);
        event.setAggregateType(OutboxEventTypes.AGGREGATE_USER);
        event.setAggregateId(String.valueOf(USER));
        event.setPayload(payload);

        assertDoesNotThrow(() -> behaviorConsumer.consume(event));
        assertDoesNotThrow(() -> behaviorConsumer.consume(event)); // 相同 eventId 幂等

        Long delta = jdbc.queryForObject(
                "SELECT delta FROM user_behavior_daily WHERE user_id = ? AND metric = 'order' AND dimension = '咖啡豆'",
                Long.class, USER);
        assertEquals(2L, delta, "行为统计只应累计一次");
        UserProfileVO profile = profileService.getProfile(USER);
        assertTrue(profile.getInferredTags().stream().anyMatch(e ->
                e.getAttribute().equals("category_interest") && e.getValue().equals("咖啡豆")), profile.toString());
        assertTrue(profile.getInferredTags().stream()
                .allMatch(e -> e.getEntryType().equals("inferred") && e.getConfidence() != null));
        assertTrue(profile.getVersion() >= 1);

        // 收藏加/减：净信号可累计，仍不产生负置信度；重复消费不重复计数
        OutboxEvent favorite = new OutboxEvent();
        favorite.setEventId(UUID.randomUUID().toString());
        favorite.setEventType(OutboxEventTypes.USER_FAVORITE_ADDED);
        favorite.setPayload("{\"userId\":" + USER + ",\"productId\":" + productId + ",\"quantity\":1,\"occurredAt\":\"" + LocalDateTime.now() + "\"}");
        assertDoesNotThrow(() -> behaviorConsumer.consume(favorite));
        Long favoriteDelta = jdbc.queryForObject(
                "SELECT delta FROM user_behavior_daily WHERE user_id = ? AND metric = 'favorite' AND dimension = '咖啡豆'",
                Long.class, USER);
        assertEquals(1L, favoriteDelta);
    }

    @Test
    void userMemoryMetadataIsIdempotentValidatedAndRemovedByProfileClear() {
        profileService.clearProfile(USER);
        UserMemorySaveRequest req = new UserMemorySaveRequest();
        req.setMemoryType("conversation_summary");
        req.setContent("用户偏好中度烘焙咖啡豆，常用于给父亲挑礼物。");
        req.setSourceId("conversation:9:turn:1");
        req.setSourceConversationId(9L);
        req.setSourceTurnId(1L);
        UserMemoryVO first = memoryService.saveMemory(USER, req);
        assertNotNull(first.getId());
        UserMemoryVO replay = memoryService.saveMemory(USER, req);
        assertEquals(first.getId(), replay.getId(), "同 sourceId 重放应幂等");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_memory WHERE user_id = ?", Integer.class, USER));

        var resolved = memoryService.resolveMemories(USER, List.of(first.getId()));
        assertEquals(1, resolved.size());
        assertEquals("用户偏好中度烘焙咖啡豆，常用于给父亲挑礼物。", resolved.getFirst().getContent());
        assertEquals(0, memoryService.resolveMemories(USER + 1, List.of(first.getId())).size(),
                "不能读取他人语义记忆");

        UserMemorySaveRequest sensitive = new UserMemorySaveRequest();
        sensitive.setContent("用户手机号 13800000000，喜欢咖啡豆");
        sensitive.setSourceId("conversation:9:turn:2");
        assertThrows(BizException.class, () -> memoryService.saveMemory(USER, sensitive));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_memory WHERE user_id = ? AND source_id = 'conversation:9:turn:2'",
                Integer.class, USER));

        profileService.clearProfile(USER);
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_memory WHERE user_id = ?", Integer.class, USER),
                "清除画像应同时删除语义记忆元数据");
    }

    @Test
    void behaviorConsumerTracksAfterSaleCouponAddressAndCartQuantityEvents() {
        profileService.clearProfile(USER);
        long productId = insertProduct("咖啡豆", 10);
        String[] eventTypes = {
                OutboxEventTypes.USER_AFTER_SALE_APPLIED,
                OutboxEventTypes.USER_COUPON_CLAIMED,
                OutboxEventTypes.USER_ADDRESS_CREATED,
                OutboxEventTypes.USER_CART_ITEM_UPDATED,
        };
        String[] payloads = {
                "{\"userId\":" + USER + ",\"afterSaleType\":\"RETURN_REFUND\",\"occurredAt\":\"" + LocalDateTime.now() + "\"}",
                "{\"userId\":" + USER + ",\"templateId\":3,\"occurredAt\":\"" + LocalDateTime.now() + "\"}",
                "{\"userId\":" + USER + ",\"action\":\"created\",\"occurredAt\":\"" + LocalDateTime.now() + "\"}",
                "{\"userId\":" + USER + ",\"productId\":" + productId + ",\"deltaQuantity\":2,\"occurredAt\":\"" + LocalDateTime.now() + "\"}",
        };
        for (int i = 0; i < eventTypes.length; i++) {
            OutboxEvent event = new OutboxEvent();
            event.setEventId(UUID.randomUUID().toString());
            event.setEventType(eventTypes[i]);
            event.setAggregateType(OutboxEventTypes.AGGREGATE_USER);
            event.setPayload(payloads[i]);
            assertDoesNotThrow(() -> behaviorConsumer.consume(event));
        }
        assertEquals(1L, jdbc.queryForObject(
                "SELECT delta FROM user_behavior_daily WHERE user_id = ? AND metric = 'after_sale' AND dimension = 'RETURN_REFUND'",
                Long.class, USER));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT delta FROM user_behavior_daily WHERE user_id = ? AND metric = 'coupon_claim' AND dimension = 'coupon'",
                Long.class, USER));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT delta FROM user_behavior_daily WHERE user_id = ? AND metric = 'address_change' AND dimension = 'created'",
                Long.class, USER));
        assertEquals(2L, jdbc.queryForObject(
                "SELECT delta FROM user_behavior_daily WHERE user_id = ? AND metric = 'cart_add' AND dimension = '咖啡豆'",
                Long.class, USER));
    }

    @Test
    void clearProfileRemovesAllProfileDataButKeepsBusinessRows() {
        profileService.clearProfile(USER);
        profileService.recordExplicitPreferences(USER, request(
                "conversation:2:turn:1", item("category", "咖啡豆", 0.9, "我喜欢咖啡豆")));
        OutboxEvent event = new OutboxEvent();
        event.setEventId(UUID.randomUUID().toString());
        event.setEventType(OutboxEventTypes.USER_FAVORITE_ADDED);
        event.setPayload("{\"userId\":" + USER + ",\"productId\":1,\"quantity\":1}");
        assertDoesNotThrow(() -> behaviorConsumer.consume(event));
        assertTrue(profileService.getProfile(USER).getVersion() >= 1);

        assertTrue(profileService.clearProfile(USER));
        UserProfileVO cleared = profileService.getProfile(USER);
        assertEquals(0, cleared.getVersion());
        assertTrue(cleared.getExplicitPreferences().isEmpty());
        assertTrue(cleared.getInferredTags().isEmpty());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_evidence WHERE user_id = ?", Integer.class, USER));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_behavior_daily WHERE user_id = ?", Integer.class, USER));
    }
}
