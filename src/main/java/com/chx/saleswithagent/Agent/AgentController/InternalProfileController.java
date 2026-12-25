package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Agent.AgentService.SemanticMemoryClient;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.UserMemoryResolveRequest;
import com.chx.saleswithagent.DTO.UserMemorySaveRequest;
import com.chx.saleswithagent.DTO.UserProfilePreferenceRequest;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.UserMemoryService;
import com.chx.saleswithagent.Service.UserProfileService;
import com.chx.saleswithagent.VO.UserMemoryVO;
import com.chx.saleswithagent.VO.UserProfileVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/**
 * Python Agent 画像内部接口（仅内部鉴权；画像主数据在 Java/MySQL）。
 */
@RestController
@Slf4j
@RequestMapping("/internal/profile")
public class InternalProfileController {

    @Resource
    private UserProfileService userProfileService;
    @Resource
    private UserMemoryService userMemoryService;
    @Resource
    private SemanticMemoryClient semanticMemoryClient;

    @GetMapping
    public Result<UserProfileVO> getProfile() {
        long userId = UserContext.requireUserId();
        return Result.ok(userProfileService.getProfile(userId));
    }

    @PostMapping("/preferences")
    public Result<UserProfileVO> savePreferences(@RequestBody UserProfilePreferenceRequest request) {
        long userId = UserContext.requireUserId();
        return Result.ok(userProfileService.recordExplicitPreferences(userId, request));
    }

    @PostMapping("/clear")
    public Result<Boolean> clearProfile() {
        long userId = UserContext.requireUserId();
        boolean cleared = userProfileService.clearProfile(userId);
        semanticMemoryClient.clearUserMemories(userId);
        return Result.ok(cleared);
    }

    /** 语义记忆层写入：Python 生成摘要后先经 Java 落 MySQL 权威元数据，再写 Milvus 向量索引。 */
    @PostMapping("/memories")
    public Result<UserMemoryVO> saveMemory(@RequestBody UserMemorySaveRequest request) {
        long userId = UserContext.requireUserId();
        return Result.ok(userMemoryService.saveMemory(userId, request));
    }

    /** Python 内联向量写入成功后回调；失败/丢失时由 Java 重试任务兜底。 */
    @PostMapping("/memories/{id}/vector-synced")
    public Result<Boolean> markVectorSynced(@PathVariable long id) {
        long userId = UserContext.requireUserId();
        return Result.ok(userMemoryService.markVectorSynced(userId, id));
    }

    /** 语义召回结果回表校验：只返回当前用户 ACTIVE 记忆（Milvus 过期/删除向量不生效）。 */
    @PostMapping("/memories/resolve")
    public Result<java.util.List<UserMemoryVO>> resolveMemories(@RequestBody UserMemoryResolveRequest request) {
        long userId = UserContext.requireUserId();
        return Result.ok(userMemoryService.resolveMemories(
                userId, request == null ? java.util.List.of() : request.getIds()));
    }
}
