package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.FeedbackDTO;
import com.chx.saleswithagent.Repository.FeedbackRepository;
import com.chx.saleswithagent.Service.FeedbackService;
import com.chx.saleswithagent.VO.FeedbackVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

/**
 * 意见反馈提交：校验输入、落库并回读落库结果。
 * userId 由 Controller 从登录上下文传入，不接受请求体自带 userId。
 */
@Service
@Slf4j
public class FeedbackServiceImpl implements FeedbackService {

    private static final Set<String> ALLOWED_TYPES = Set.of("功能建议", "使用问题", "界面体验", "其他");
    private static final int MAX_TYPE_LENGTH = 20;
    private static final int MAX_CONTENT_LENGTH = 500;
    private static final int MAX_CONTACT_LENGTH = 100;

    private final FeedbackRepository feedbackRepository;

    public FeedbackServiceImpl(FeedbackRepository feedbackRepository) {
        this.feedbackRepository = feedbackRepository;
    }

    @Override
    @Transactional
    public FeedbackVO submitFeedback(long userId, FeedbackDTO dto) {
        if (userId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "未登录");
        }
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "反馈信息不能为空");
        }
        String type = normalizeRequired(dto.getType(), "反馈类型", MAX_TYPE_LENGTH);
        if (!ALLOWED_TYPES.contains(type)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "反馈类型不合法");
        }
        String content = normalizeRequired(dto.getContent(), "反馈内容", MAX_CONTENT_LENGTH);
        String contact = normalizeOptional(dto.getContact(), "联系方式", MAX_CONTACT_LENGTH);

        long id = feedbackRepository.insert(userId, type, content, contact);
        FeedbackVO saved = feedbackRepository.findById(id);
        if (saved == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "反馈提交失败，请稍后重试");
        }
        // 不把反馈内容/联系方式打进日志，避免敏感信息扩散
        log.info("意见反馈已落库 userId={} feedbackId={} type={}", userId, id, type);
        return saved;
    }

    private static String normalizeRequired(String value, String label, int maxLength) {
        if (value == null || value.trim().isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, label + "不能为空");
        }
        String normalized = value.trim();
        if (normalized.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, label + "不能超过" + maxLength + "个字符");
        }
        return normalized;
    }

    private static String normalizeOptional(String value, String label, int maxLength) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, label + "不能超过" + maxLength + "个字符");
        }
        return normalized;
    }
}
