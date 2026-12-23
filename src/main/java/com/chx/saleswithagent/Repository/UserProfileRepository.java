package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.UserProfileEntryVO;
import com.chx.saleswithagent.VO.UserProfileVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户画像主数据仓储（MySQL 为权威）。
 *
 * 表：user_profile / user_profile_entry / user_profile_evidence / user_behavior_daily，
 * 见 docs/sql/user_profile.sql。
 */
@Repository
public class UserProfileRepository {

    public record CategoryScore(String category, long score, long evidenceCount) {
    }

    /** 开放属性注册表元数据。 */
    public record AttributeMeta(String key, String label, String cardinality) {
    }

    private final JdbcTemplate jdbc;

    public UserProfileRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读取当前有效画像（过滤过期推断标签）；无画像返回空 VO。 */
    public UserProfileVO loadProfile(long userId) {
        UserProfileVO vo = new UserProfileVO();
        vo.setUserId(userId);
        List<UserProfileVO> headers = jdbc.query(
                "SELECT version, updated_at FROM user_profile WHERE user_id = ?",
                (rs, i) -> {
                    UserProfileVO v = new UserProfileVO();
                    v.setVersion(rs.getInt("version"));
                    var ts = rs.getTimestamp("updated_at");
                    v.setUpdatedAt(ts == null ? null : ts.toLocalDateTime());
                    return v;
                }, userId);
        if (headers.isEmpty()) {
            vo.setVersion(0);
            return vo;
        }
        vo.setVersion(headers.getFirst().getVersion());
        vo.setUpdatedAt(headers.getFirst().getUpdatedAt());
        List<UserProfileEntryVO> entries = jdbc.query(
                "SELECT e.id, e.entry_type, e.attribute, " +
                        "COALESCE(e.attribute_label, a.attribute_label, e.attribute) AS attribute_label, " +
                        "e.value, e.confidence, e.evidence_count, e.source, " +
                        "e.last_evidence_at, e.expires_at, e.updated_at " +
                        "FROM user_profile_entry e " +
                        "LEFT JOIN user_profile_attribute a ON a.attribute_key = e.attribute " +
                        "WHERE e.user_id = ? AND (e.expires_at IS NULL OR e.expires_at > NOW()) " +
                        "ORDER BY e.entry_type, e.confidence DESC, e.updated_at DESC, e.id DESC",
                (rs, i) -> {
                    UserProfileEntryVO e = new UserProfileEntryVO();
                    e.setId(rs.getLong("id"));
                    e.setEntryType(rs.getString("entry_type"));
                    e.setAttribute(rs.getString("attribute"));
                    e.setAttributeLabel(rs.getString("attribute_label"));
                    e.setValue(rs.getString("value"));
                    e.setConfidence(rs.getBigDecimal("confidence") == null ? null : rs.getBigDecimal("confidence").doubleValue());
                    e.setEvidenceCount(rs.getInt("evidence_count"));
                    e.setSource(rs.getString("source"));
                    var last = rs.getTimestamp("last_evidence_at");
                    e.setLastEvidenceAt(last == null ? null : last.toLocalDateTime());
                    var exp = rs.getTimestamp("expires_at");
                    e.setExpiresAt(exp == null ? null : exp.toLocalDateTime());
                    var up = rs.getTimestamp("updated_at");
                    e.setUpdatedAt(up == null ? null : up.toLocalDateTime());
                    return e;
                }, userId);
        for (UserProfileEntryVO e : entries) {
            if ("inferred".equals(e.getEntryType())) {
                vo.getInferredTags().add(e);
            } else {
                vo.getExplicitPreferences().add(e);
            }
        }
        return vo;
    }

    /** 画像版本 +1；不存在则创建。 */
    public void touchProfile(long userId) {
        jdbc.update(
                "INSERT INTO user_profile (user_id, version) VALUES (?, 1) " +
                        "ON DUPLICATE KEY UPDATE version = version + 1, updated_at = NOW()",
                userId);
    }

    /** 插入显式偏好证据；同一来源重复重试返回 false（幂等）。 */
    public boolean insertEvidenceIfAbsent(long userId, String attribute, String value,
                                          String sourceId, String evidence, double confidence) {
        return jdbc.update(
                "INSERT IGNORE INTO user_profile_evidence " +
                        "(user_id, entry_type, attribute, value, source_type, source_id, evidence_text, confidence) " +
                        "VALUES (?, 'explicit', ?, ?, 'conversation', ?, ?, ?)",
                userId, attribute, value, sourceId, truncate(evidence, 500), confidence) == 1;
    }

    /** 单值显式属性改值时，旧值不再作为当前画像保留（证据表保留审计）。 */
    public void deleteOtherExplicitValues(long userId, String attribute, String keepValue) {
        jdbc.update(
                "DELETE FROM user_profile_entry WHERE user_id = ? AND entry_type = 'explicit' " +
                        "AND attribute = ? AND value <> ?",
                userId, attribute, keepValue);
    }

    /**
     * 自动登记开放属性：无 pending/人工审核，普通属性直接生效。
     * 精确 key 命中优先；否则按中文 label 唯一键自动合并到已有 canonical key（同义属性自动归并）。
     */
    public AttributeMeta ensureAttribute(String key, String label, String cardinality, String source) {
        String safeKey = truncate(key, 64);
        String safeLabel = truncate(label == null || label.isBlank() ? safeKey : label, 100);
        String safeCardinality = "single".equalsIgnoreCase(cardinality) ? "single" : "multi";
        jdbc.update(
                "INSERT IGNORE INTO user_profile_attribute " +
                        "(attribute_key, attribute_label, value_type, cardinality, sensitivity, source) " +
                        "VALUES (?, ?, 'string', ?, 'normal', ?)",
                safeKey, safeLabel, safeCardinality, source == null ? "llm" : source);
        List<AttributeMeta> rows = jdbc.query(
                "SELECT attribute_key, attribute_label, cardinality FROM user_profile_attribute WHERE attribute_key = ?",
                (rs, i) -> new AttributeMeta(rs.getString("attribute_key"),
                        rs.getString("attribute_label"), rs.getString("cardinality")),
                safeKey);
        if (rows.isEmpty()) {
            rows = jdbc.query(
                    "SELECT attribute_key, attribute_label, cardinality FROM user_profile_attribute WHERE attribute_label = ?",
                    (rs, i) -> new AttributeMeta(rs.getString("attribute_key"),
                            rs.getString("attribute_label"), rs.getString("cardinality")),
                    safeLabel);
        }
        if (rows.isEmpty()) {
            throw new IllegalStateException("画像属性注册失败: " + safeKey);
        }
        return rows.getFirst();
    }

    /** 显式偏好条目 upsert（同属性同值累计证据数），并同步中文展示标签。 */
    public void upsertExplicitEntry(long userId, String attribute, String attributeLabel,
                                    String value, double confidence) {
        jdbc.update(
                "INSERT INTO user_profile_entry " +
                        "(user_id, entry_type, attribute, attribute_label, value, confidence, evidence_count, source, last_evidence_at, expires_at) " +
                        "VALUES (?, 'explicit', ?, ?, ?, ?, 1, 'conversation', NOW(), NULL) " +
                        "ON DUPLICATE KEY UPDATE attribute_label = VALUES(attribute_label), " +
                        "confidence = GREATEST(confidence, VALUES(confidence)), " +
                        "evidence_count = evidence_count + 1, source = VALUES(source), " +
                        "last_evidence_at = NOW(), expires_at = NULL, updated_at = NOW()",
                userId, attribute, attributeLabel, value, confidence);
    }

    /** 行为推断：删除旧的推断类目标签后重建当前窗口 Top-N。 */
    public void replaceInferredCategoryTags(long userId, List<CategoryScore> scores) {
        ensureAttribute("category_interest", "行为偏好品类", "multi", "seed");
        jdbc.update(
                "DELETE FROM user_profile_entry WHERE user_id = ? AND entry_type = 'inferred' " +
                        "AND attribute = 'category_interest'",
                userId);
        for (CategoryScore s : scores) {
            double confidence = Math.min(0.95, 0.50 + 0.05 * s.score());
            jdbc.update(
                    "INSERT INTO user_profile_entry " +
                            "(user_id, entry_type, attribute, attribute_label, value, confidence, evidence_count, source, last_evidence_at, expires_at) " +
                            "VALUES (?, 'inferred', 'category_interest', '行为偏好品类', ?, ?, ?, 'behavior', NOW(), DATE_ADD(NOW(), INTERVAL 90 DAY)) " +
                            "ON DUPLICATE KEY UPDATE attribute_label = VALUES(attribute_label), confidence = VALUES(confidence), " +
                            "evidence_count = VALUES(evidence_count), " +
                            "source = VALUES(source), last_evidence_at = NOW(), expires_at = VALUES(expires_at), updated_at = NOW()",
                    userId, s.category(), confidence, Math.toIntExact(Math.min(Integer.MAX_VALUE, s.evidenceCount())));
        }
    }

    /** 清理已过期推断标签，避免过期条目占用每用户容量。 */
    public int deleteExpiredEntries(long userId) {
        return jdbc.update(
                "DELETE FROM user_profile_entry WHERE user_id = ? AND expires_at IS NOT NULL AND expires_at <= NOW()",
                userId);
    }

    public int countEntries(long userId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_profile_entry WHERE user_id = ?", Integer.class, userId);
        return count == null ? 0 : count;
    }

    /** 容量淘汰候选：按贡献度在 Java 计算，SQL 只负责取数（避免过期条目参与排序）。 */
    public List<UserProfileEntryVO> listEntriesForEviction(long userId) {
        return jdbc.query(
                "SELECT id, entry_type, attribute, attribute_label, value, confidence, evidence_count, " +
                        "source, last_evidence_at, expires_at, updated_at FROM user_profile_entry " +
                        "WHERE user_id = ? AND (expires_at IS NULL OR expires_at > NOW())",
                (rs, i) -> {
                    UserProfileEntryVO e = new UserProfileEntryVO();
                    e.setId(rs.getLong("id"));
                    e.setEntryType(rs.getString("entry_type"));
                    e.setAttribute(rs.getString("attribute"));
                    e.setAttributeLabel(rs.getString("attribute_label"));
                    e.setValue(rs.getString("value"));
                    e.setConfidence(rs.getBigDecimal("confidence") == null ? null : rs.getBigDecimal("confidence").doubleValue());
                    e.setEvidenceCount(rs.getInt("evidence_count"));
                    e.setSource(rs.getString("source"));
                    var last = rs.getTimestamp("last_evidence_at");
                    e.setLastEvidenceAt(last == null ? null : last.toLocalDateTime());
                    var exp = rs.getTimestamp("expires_at");
                    e.setExpiresAt(exp == null ? null : exp.toLocalDateTime());
                    var up = rs.getTimestamp("updated_at");
                    e.setUpdatedAt(up == null ? null : up.toLocalDateTime());
                    return e;
                }, userId);
    }

    public int deleteEntriesByIds(long userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        List<Long> clean = ids.stream().filter(id -> id != null && id > 0).distinct().toList();
        if (clean.isEmpty()) return 0;
        String placeholders = String.join(",", java.util.Collections.nCopies(clean.size(), "?"));
        Object[] args = new Object[clean.size() + 1];
        args[0] = userId;
        for (int i = 0; i < clean.size(); i++) args[i + 1] = clean.get(i);
        return jdbc.update(
                "DELETE FROM user_profile_entry WHERE user_id = ? AND id IN (" + placeholders + ")",
                args);
    }

    /** 行为日统计 upsert：Outbox 消费者按事件增量写。 */
    public void upsertBehaviorDaily(long userId, LocalDate statDate, String metric,
                                    String dimension, long delta) {
        jdbc.update(
                "INSERT INTO user_behavior_daily (user_id, stat_date, metric, dimension, delta) " +
                        "VALUES (?, ?, ?, ?, ?) " +
                        "ON DUPLICATE KEY UPDATE delta = delta + VALUES(delta), updated_at = NOW()",
                userId, statDate, metric, dimension, delta);
    }

    /** 按最近 windowDays 天行为打分，加权选出偏好类目 TopN。 */
    public List<CategoryScore> selectCategoryScores(long userId, int windowDays, int limit) {
        String sql = "SELECT dimension AS category, " +
                "SUM(CASE metric WHEN 'order' THEN delta * 3 WHEN 'favorite' THEN delta * 2 " +
                "WHEN 'cart_add' THEN delta WHEN 'review' THEN delta * 2 ELSE 0 END) AS score, " +
                "SUM(CASE WHEN delta > 0 THEN delta ELSE 0 END) AS evidence_count " +
                "FROM user_behavior_daily WHERE user_id = ? " +
                "AND stat_date >= DATE_SUB(CURDATE(), INTERVAL ? DAY) " +
                "GROUP BY dimension HAVING score >= 3 ORDER BY score DESC, dimension ASC LIMIT ?";
        return jdbc.query(sql, (rs, i) -> new CategoryScore(
                rs.getString("category"),
                rs.getLong("score"),
                rs.getLong("evidence_count")), userId, Math.max(1, windowDays) - 1, limit);
    }

    public String findProductCategory(long productId) {
        List<String> rows = jdbc.query(
                "SELECT category FROM products WHERE id = ?",
                (rs, i) -> rs.getString(1), productId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 用户清除画像：清空显式偏好、推断标签、证据和行为统计（不删源业务数据）。 */
    public void clearProfile(long userId) {
        jdbc.update("DELETE FROM user_profile_evidence WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM user_profile_entry WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM user_behavior_daily WHERE user_id = ?", userId);
        // 语义记忆元数据也是画像一部分；Milvus 向量索引由 Controller 侧调用 Python 清理
        jdbc.update("DELETE FROM user_memory WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM user_profile WHERE user_id = ?", userId);
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
