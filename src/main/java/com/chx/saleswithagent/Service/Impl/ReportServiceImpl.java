package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.ReportDTO;
import com.chx.saleswithagent.Repository.ReportRepository;
import com.chx.saleswithagent.Service.ReportService;
import com.chx.saleswithagent.VO.ReportVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

/**
 * 举报中心提交：校验输入、落库并回读落库结果。
 * userId 由 Controller 从登录上下文传入，不接受请求体自带 userId，避免伪造他人提交。
 */
@Service
@Slf4j
public class ReportServiceImpl implements ReportService {

    private static final Set<String> ALLOWED_TYPES = Set.of("商品问题", "虚假宣传", "违规内容", "其他");
    private static final int MAX_TYPE_LENGTH = 20;
    private static final int MAX_TARGET_LENGTH = 128;
    private static final int MAX_CONTENT_LENGTH = 500;

    private final ReportRepository reportRepository;

    public ReportServiceImpl(ReportRepository reportRepository) {
        this.reportRepository = reportRepository;
    }

    @Override
    @Transactional
    public ReportVO submitReport(long userId, ReportDTO dto) {
        if (userId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "未登录");
        }
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "举报信息不能为空");
        }
        String type = normalizeRequired(dto.getType(), "举报类型", MAX_TYPE_LENGTH);
        if (!ALLOWED_TYPES.contains(type)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "举报类型不合法");
        }
        String content = normalizeRequired(dto.getContent(), "举报内容", MAX_CONTENT_LENGTH);
        String target = normalizeOptional(dto.getTarget(), "涉及订单号或商品ID", MAX_TARGET_LENGTH);

        long id = reportRepository.insert(userId, type, target, content);
        ReportVO saved = reportRepository.findById(id);
        if (saved == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "举报提交失败，请稍后重试");
        }
        // 不把举报内容/涉及目标打进日志，避免敏感信息扩散
        log.info("举报已落库 userId={} reportId={} type={}", userId, id, type);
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
