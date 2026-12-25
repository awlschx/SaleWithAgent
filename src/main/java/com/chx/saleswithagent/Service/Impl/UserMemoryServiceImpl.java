package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.UserMemorySaveRequest;
import com.chx.saleswithagent.Repository.UserMemoryRepository;
import com.chx.saleswithagent.Service.UserMemoryService;
import com.chx.saleswithagent.VO.UserMemoryVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 用户语义记忆元数据服务：MySQL 是权威；Milvus 只做向量检索索引。
 * Python 生成摘要 → Java 校验/落元数据 → Python 写入/检索 Milvus → 召回后用 Java resolve 回表校验。
 */
@Service
@Slf4j
public class UserMemoryServiceImpl implements UserMemoryService {

    static final Set<String> ALLOWED_TYPES = Set.of(
            "conversation_summary", "preference_note", "service_note");
    private static final int MAX_CONTENT_LENGTH = 1200;
    private static final Pattern SENSITIVE_RE = Pattern.compile(
            "(?:1[3-9]\\d{9}|[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}|(?<!\\d)\\d{17}[\\dXx](?!\\d))");

    @Resource
    private UserMemoryRepository memoryRepository;
    @Resource
    private MeterRegistry meterRegistry;

    @Override
    @Transactional
    public UserMemoryVO saveMemory(long userId, UserMemorySaveRequest request) {
        if (request == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少语义记忆请求");
        }
        String content = trim(request.getContent());
        String sourceId = trim(request.getSourceId());
        String memoryType = trim(request.getMemoryType());
        if (memoryType.isEmpty()) {
            memoryType = "conversation_summary";
        }
        if (!ALLOWED_TYPES.contains(memoryType)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "不支持的语义记忆类型: " + memoryType);
        }
        if (sourceId.isEmpty() || sourceId.length() > 128) {
            throw new BizException(ErrorCode.COMMON_ERROR, "语义记忆来源标识缺失或过长");
        }
        if (content.isEmpty() || content.length() > MAX_CONTENT_LENGTH) {
            throw new BizException(ErrorCode.COMMON_ERROR, "语义记忆内容不能为空或过长");
        }
        if (SENSITIVE_RE.matcher(content).find()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "语义记忆内容包含手机号/邮箱/证件号等敏感信息，拒绝保存");
        }
        String hash = sha256(memoryType + "|" + content);
        UserMemoryVO vo = memoryRepository.saveIfAbsent(
                userId, memoryType, content, hash, sourceId,
                request.getSourceConversationId(), request.getSourceTurnId());
        if (vo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "语义记忆保存失败");
        }
        meterRegistry.counter("profile.semantic.memory.saved").increment();
        log.info("semantic memory saved userId={} memoryId={} type={} sourceId={}",
                userId, vo.getId(), vo.getMemoryType(), sourceId);
        return vo;
    }

    @Override
    @Transactional(readOnly = true)
    public List<UserMemoryVO> resolveMemories(long userId, List<Long> ids) {
        return memoryRepository.findActiveByIds(userId, ids);
    }

    @Override
    @Transactional
    public boolean markVectorSynced(long userId, long memoryId) {
        if (userId <= 0 || memoryId <= 0) {
            return false;
        }
        boolean ok = memoryRepository.markVectorSynced(userId, memoryId);
        if (ok) {
            meterRegistry.counter("profile.semantic.memory.vector_synced").increment();
        }
        return ok;
    }

    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
