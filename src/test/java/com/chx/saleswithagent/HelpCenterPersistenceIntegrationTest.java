package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.DTO.FeedbackDTO;
import com.chx.saleswithagent.DTO.ReportDTO;
import com.chx.saleswithagent.Service.FeedbackService;
import com.chx.saleswithagent.Service.ReportService;
import com.chx.saleswithagent.VO.FeedbackVO;
import com.chx.saleswithagent.VO.ReportVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 举报中心 / 意见反馈落库集成测试（真实 MySQL，事务回滚）：
 * 验证写入 reports/feedbacks 表、按主键回读结果、trim/选填归一化与服务端校验。
 */
@SpringBootTest
@Transactional
class HelpCenterPersistenceIntegrationTest {

    private static final long USER_ID = 900001L;

    @Resource
    private ReportService reportService;
    @Resource
    private FeedbackService feedbackService;
    @Resource
    private JdbcTemplate jdbc;

    @Test
    void reportSubmissionPersistsAndReturnsSavedRow() {
        ReportDTO dto = new ReportDTO();
        dto.setType(" 商品问题 ");
        dto.setTarget(" SG20261222000000001 ");
        dto.setContent(" 收到的商品与描述不符，请核实 ");

        ReportVO saved = reportService.submitReport(USER_ID, dto);
        assertNotNull(saved);
        assertNotNull(saved.getId());
        assertTrue(saved.getId() > 0);
        assertEquals("商品问题", saved.getType());
        assertEquals("SG20261222000000001", saved.getTarget());
        assertEquals("收到的商品与描述不符，请核实", saved.getContent());
        assertEquals(0, saved.getStatus());
        assertNotNull(saved.getCreatedAt());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT user_id, type, target, content, status FROM reports WHERE id = ?", saved.getId());
        assertEquals(USER_ID, ((Number) row.get("user_id")).longValue());
        assertEquals("商品问题", row.get("type"));
        assertEquals("SG20261222000000001", row.get("target"));
        assertEquals("收到的商品与描述不符，请核实", row.get("content"));
        assertEquals(0, ((Number) row.get("status")).intValue());

        // 选填 target 传空白时归一化为 NULL，不写空字符串
        ReportDTO withoutTarget = report("其他", "   ", "希望核查平台规则");
        ReportVO savedWithoutTarget = reportService.submitReport(USER_ID, withoutTarget);
        assertNull(savedWithoutTarget.getTarget());
        assertNull(jdbc.queryForObject(
                "SELECT target FROM reports WHERE id = ?", String.class, savedWithoutTarget.getId()));
    }

    @Test
    void reportRejectsInvalidInput() {
        BizException blank = assertThrows(BizException.class,
                () -> reportService.submitReport(USER_ID, report("商品问题", null, "   ")));
        assertTrue(blank.getMessage().contains("举报内容不能为空"), blank.getMessage());

        BizException badType = assertThrows(BizException.class,
                () -> reportService.submitReport(USER_ID, report("不存在的类型", null, "内容")));
        assertTrue(badType.getMessage().contains("举报类型不合法"), badType.getMessage());

        BizException tooLongContent = assertThrows(BizException.class,
                () -> reportService.submitReport(USER_ID, report("商品问题", null, "x".repeat(501))));
        assertTrue(tooLongContent.getMessage().contains("不能超过500个字符"), tooLongContent.getMessage());

        BizException tooLongTarget = assertThrows(BizException.class,
                () -> reportService.submitReport(USER_ID, report("商品问题", "x".repeat(129), "内容")));
        assertTrue(tooLongTarget.getMessage().contains("不能超过128个字符"), tooLongTarget.getMessage());
    }

    @Test
    void feedbackSubmissionPersistsAndReturnsSavedRow() {
        FeedbackDTO dto = new FeedbackDTO();
        dto.setType(" 功能建议 ");
        dto.setContent(" 希望增加夜间模式开关 ");
        dto.setContact(" 13800000000 ");

        FeedbackVO saved = feedbackService.submitFeedback(USER_ID, dto);
        assertNotNull(saved);
        assertNotNull(saved.getId());
        assertTrue(saved.getId() > 0);
        assertEquals("功能建议", saved.getType());
        assertEquals("希望增加夜间模式开关", saved.getContent());
        assertEquals("13800000000", saved.getContact());
        assertEquals(0, saved.getStatus());
        assertNotNull(saved.getCreatedAt());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT user_id, type, content, contact, status FROM feedbacks WHERE id = ?", saved.getId());
        assertEquals(USER_ID, ((Number) row.get("user_id")).longValue());
        assertEquals("功能建议", row.get("type"));
        assertEquals("希望增加夜间模式开关", row.get("content"));
        assertEquals("13800000000", row.get("contact"));
        assertEquals(0, ((Number) row.get("status")).intValue());

        // 联系方式选填，空白归一化为 NULL
        FeedbackDTO withoutContact = new FeedbackDTO();
        withoutContact.setType("用户自己填写的反馈类型");
        withoutContact.setContent("内容");
        withoutContact.setContact("   ");
        // 类型必须走白名单，避免任意值绕过前端约束
        BizException badType = assertThrows(BizException.class,
                () -> feedbackService.submitFeedback(USER_ID, withoutContact));
        assertTrue(badType.getMessage().contains("反馈类型不合法"), badType.getMessage());

        FeedbackDTO noContact = new FeedbackDTO();
        noContact.setType("界面体验");
        noContact.setContent(" 字体可以再大一点 ");
        noContact.setContact("   ");
        FeedbackVO savedWithoutContact = feedbackService.submitFeedback(USER_ID, noContact);
        assertNull(savedWithoutContact.getContact());
        assertNull(jdbc.queryForObject(
                "SELECT contact FROM feedbacks WHERE id = ?", String.class, savedWithoutContact.getId()));
    }

    @Test
    void feedbackRejectsInvalidInput() {
        FeedbackDTO blank = new FeedbackDTO();
        blank.setType("功能建议");
        blank.setContent("  ");
        BizException blankEx = assertThrows(BizException.class,
                () -> feedbackService.submitFeedback(USER_ID, blank));
        assertTrue(blankEx.getMessage().contains("反馈内容不能为空"), blankEx.getMessage());

        FeedbackDTO tooLong = new FeedbackDTO();
        tooLong.setType("功能建议");
        tooLong.setContent("x".repeat(501));
        BizException tooLongEx = assertThrows(BizException.class,
                () -> feedbackService.submitFeedback(USER_ID, tooLong));
        assertTrue(tooLongEx.getMessage().contains("不能超过500个字符"), tooLongEx.getMessage());

        FeedbackDTO tooLongContact = new FeedbackDTO();
        tooLongContact.setType("功能建议");
        tooLongContact.setContent("内容");
        tooLongContact.setContact("x".repeat(101));
        BizException contactEx = assertThrows(BizException.class,
                () -> feedbackService.submitFeedback(USER_ID, tooLongContact));
        assertTrue(contactEx.getMessage().contains("不能超过100个字符"), contactEx.getMessage());

        BizException unauth = assertThrows(BizException.class,
                () -> feedbackService.submitFeedback(0L, tooLongContact));
        assertTrue(unauth.getMessage().contains("未登录"), unauth.getMessage());
    }

    private static ReportDTO report(String type, String target, String content) {
        ReportDTO dto = new ReportDTO();
        dto.setType(type);
        dto.setTarget(target);
        dto.setContent(content);
        return dto;
    }
}
